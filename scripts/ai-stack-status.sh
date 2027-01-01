#!/usr/bin/env bash
# Local dev stack only. Keep probes read-only and output limited to known values.
# Bash 3.2: no associative arrays, GNU timeout, nc, curl, jq or Python required.

usage() {
    printf '%s\n' 'Usage: scripts/ai-stack-status.sh [--json] [--timeout SECONDS] [--offline-check [--mock-up LIST]]
  --json           Emit one JSON object. By default print a human summary.
  --timeout N      Per-operation timeout in seconds, 1..60 (default 1).
  --offline-check  Simulate all services down without opening sockets.
  --mock-up LIST   Simulate comma-separated postgres,redis,boot,pc (offline only).
                   Use boot-open for an open port without a healthy Actuator.
  -h, --help       Show this help.

Probes 127.0.0.1 only. Exported MUGSUN_DB_PORT, MUGSUN_REDIS_PORT, SERVER_PORT
and VITE_PORT override defaults. No configuration or credential files are read.
Run nextCommands from mugsun-boot with requiredEnv already exported.
Run foreground Boot and PC in separate terminals. Commands are never executed.
Exit 0 for a report (including missing services), 2 for invalid arguments.'
}

invalid_args() {
    printf '%s\n' 'Invalid arguments. See scripts/ai-stack-status.sh --help.' >&2
    exit 2
}

# Never interpolate external strings into JSON, shell commands or diagnostics.
port_or_default() {
    if [[ $1 =~ ^[1-9][0-9]{0,4}$ ]] && (( $1 <= 65535 )); then
        printf '%s' "$1"
    else
        printf '%s' "$2"
    fi
}

installed() {
    if type -P "$1" >/dev/null 2>&1; then printf true; else printf false; fi
}

java_major() {
    local binary=$1 output='' worker previous flags=$-
    local pattern=$'\n''(openjdk|java) version "(1\.)?([1-9][0-9]{0,2})([.+_-]|")'
    # Run the selected executable with a clean environment. Only the numeric
    # major crosses the pipe, even if a wrapper prints arbitrary diagnostics.
    [[ $binary == /* ]] || binary=./$binary
    # Use exec so a slow launcher cannot hold the caller's output pipes open.
    # One bounded read also handles version lines without a final newline.
    # Bash 3.2 throws on even ${!:-} under nounset before the first job.
    set +u
    previous=$!
    exec 4< <(PATH=/usr/bin:/bin; exec env -i LC_ALL=C "$binary" -version </dev/null 2>&1)
    worker=$!
    [[ $flags != *u* ]] || set -u
    IFS= read -r -t "$timeout" -d '' -n 8192 output <&4 || :
    exec 4<&-
    # A shell that does not expose the process substitution PID may leave
    # $! unchanged. Never signal a background job belonging to the caller.
    if [[ $worker != "$previous" && $worker =~ ^[1-9][0-9]+$ ]]; then
        kill "$worker" 2>/dev/null || :
    fi
    [[ $'\n'$output =~ $pattern ]] || return 1
    printf '%s' "${BASH_REMATCH[3]}"
}

repo_root() {
    # Resolve file symlinks without GNU readlink -f. Relative links are
    # relative to their own parent, including when that parent is a symlink.
    local file=${BASH_SOURCE[0]} link hops=0
    [[ $file == /* ]] || file=./$file
    while [[ -L $file ]]; do
        (( ++hops <= 40 )) || return 1
        # Preserve newlines in the target through command substitution.
        link=$(command -p readlink "$file" && printf .) || return 1
        link=${link%$'\n.'}
        if [[ $link == /* ]]; then file=$link; else file=${file%/*}/$link; fi
    done
    # Use only for file tests. Never serialize workspace paths into reports.
    printf '%s/..' "${file%/*}"
}

# In the public Actuator response, groups can precede the aggregate status.
# Never match a nested component's UP. HTTP/1.0 avoids chunk framing.
actuator_up() {
    local response='' body
    local ok='^HTTP/1\.[01] 200[[:space:]]'
    local groups='"groups"[[:space:]]*:[[:space:]]*\[[^][]*\][[:space:]]*'
    local up='"status"[[:space:]]*:[[:space:]]*"UP"[[:space:]]*'
    local aggregate="^[[:space:]]*[{][[:space:]]*($groups,[[:space:]]*)?$up(,.*)?[}][[:space:]]*$"
    IFS= read -r -t "$timeout" -d '' -n 16384 response || :
    [[ $response =~ $ok && $response == *$'\r\n\r\n'* ]] || return 1
    body=${response#*$'\r\n\r\n'}
    [[ $body =~ $aggregate ]]
}

socket_probe() {
    local port=$1
    exec 3<>"/dev/tcp/127.0.0.1/$port" || return 1
    printf 'open\n'
    if [[ $2 == boot ]]; then
        printf 'GET /actuator/health HTTP/1.0\r\nHost: 127.0.0.1:%s\r\nAccept: application/json\r\nConnection: close\r\n\r\n' "$port" >&3 || return 1
        actuator_up <&3 && printf 'up\n'
    fi
}

probe() {
    local name=$1 port=$2 marker
    if [[ $offline == true ]]; then
        if [[ ,$mock_up, == *,$name,* ]]; then
            printf up
        elif [[ $name == boot && ,$mock_up, == *,boot-open,* ]]; then
            printf unhealthy
        else
            printf down
        fi
        return
    fi

    # Bound the connect wait independently of the HTTP read. The worker
    # communicates only fixed markers, never socket data or error messages.
    {
        if ! IFS= read -r -t "$timeout" marker || [[ $marker != open ]]; then
            printf down
        elif [[ $name == boot ]] && { ! IFS= read -r -t "$timeout" marker || [[ $marker != up ]]; }; then
            printf unhealthy
        else
            printf up
        fi
    } < <(socket_probe "$port" "$name" 2>/dev/null)
}

plan_startup() {
    required_env=()
    commands=()
    if [[ $postgres == down || $redis == down ]]; then
        required_env+=(MUGSUN_POSTGRES_SUPER_PASSWORD)
        local compose='docker compose up -d --wait'
        # Both services share the same Compose file and its mandatory variables.
        if [[ $postgres == up ]]; then compose="$compose redis"; fi
        if [[ $redis == up ]]; then compose="$compose postgres"; fi
        commands+=("$compose")
    fi
    if [[ $postgres == down || $redis == down || $boot == down ]]; then
        required_env+=(MUGSUN_DB_PASSWORD MUGSUN_REDIS_PASSWORD)
    fi
    if [[ $boot == down ]]; then
        commands+=('./mvnw -pl mugsun-boot-server -am package -DskipTests'
                   'java -jar mugsun-boot-server/target/mugsun-boot.jar --spring.profiles.active=dev')
    elif [[ $boot == unhealthy ]]; then
        commands+=('scripts/ai-stack-status.sh --json')
    fi
    if [[ $pc == down ]]; then
        if [[ ${repos[1]} == false ]]; then
            commands+=('git clone https://github.com/mugsun/mugsun-pc.git ../mugsun-pc')
        fi
        commands+=('(cd ../mugsun-pc && pnpm install && pnpm dev)')
    fi
}

# Only constant names and commands from plan_startup (no quotes or escapes).
json_list() {
    local value separator=''
    printf '['
    for value in "$@"; do
        printf '%s"%s"' "$separator" "$value"
        separator=,
    done
    printf ']'
}

print_report() {
    local i listening
    if [[ $json == true ]]; then
        printf '{"offline":%s,"ready":%s,"timeout":%s,' "$offline" "$ready" "$timeout"
        printf '"tools":{"java":{"installed":%s,"major":%s,"meetsMinimum":%s}' "$java" "$major" "$java_ok"
        for i in "${!tool_names[@]}"; do printf ',"%s":%s' "${tool_names[i]}" "${tools[i]}"; done
        printf '},"repos":{'
    else
        printf 'Local dev stack (offline=%s, ready=%s, timeout=%ss)\n' "$offline" "$ready" "$timeout"
        printf 'Tools: java=%s (major=%s, >=25=%s)' "$java" "$major" "$java_ok"
        for i in "${!tool_names[@]}"; do printf ' %s=%s' "${tool_names[i]}" "${tools[i]}"; done
        printf '\nRepos:'
    fi
    for i in "${!repo_names[@]}"; do
        if [[ $json == true ]]; then
            (( i == 0 )) || printf ','
            printf '"%s":%s' "${repo_names[i]}" "${repos[i]}"
        else
            printf ' %s=%s' "${repo_names[i]}" "${repos[i]}"
        fi
    done
    if [[ $json == true ]]; then printf '},"services":{'; else printf '\n'; fi
    for i in "${!services[@]}"; do
        if [[ $json == true ]]; then
            (( i == 0 )) || printf ','
            listening=true
            [[ ${states[i]} == down ]] && listening=false
            printf '"%s":{"port":%s,"listening":%s' "${services[i]}" "${ports[i]}" "$listening"
            if [[ ${services[i]} == boot ]]; then
                printf ',"healthPath":"/actuator/health","healthy":%s' "$healthy"
            fi
            printf '}'
        else
            printf '  %-9s 127.0.0.1:%s%s  %s\n' "${services[i]}" "${ports[i]}" "${paths[i]}" "${states[i]}"
        fi
    done
    if [[ $json == true ]]; then
        printf '},"requiredEnv":'
        # Bash 3.2 treats empty arrays as unset under nounset. Pass zero
        # arguments for [] while retaining each nonempty element verbatim.
        json_list ${required_env[@]+"${required_env[@]}"}
        printf ',"nextCommands":'
        json_list ${commands[@]+"${commands[@]}"}
        printf '}\n'
    else
        if (( ${#required_env[@]} )); then printf 'Export first: %s\n' "${required_env[*]}"; fi
        if (( ${#commands[@]} )); then
            printf 'Next commands from mugsun-boot (separate terminals for Boot and PC):\n'
            printf '  %s\n' "${commands[@]}"
        fi
    fi
}

main() {
    export LC_ALL=C
    local json=false offline=false help=false timeout=1 mock_up='' root
    local valid_mock='^(postgres|redis|boot|boot-open|pc)(,(postgres|redis|boot|boot-open|pc))*$'
    while (( $# )); do
        case $1 in
            --json) json=true ;;
            --timeout)
                [[ ${2-} =~ ^([1-9]|[1-5][0-9]|60)$ ]] || invalid_args
                timeout=$2
                shift ;;
            --offline-check) offline=true ;;
            --mock-up)
                [[ -z $mock_up && ${2-} =~ $valid_mock ]] || invalid_args
                mock_up=$2
                shift ;;
            -h|--help) help=true ;;
            *) invalid_args ;;
        esac
        shift
    done
    if [[ -n $mock_up ]]; then
        [[ $offline == true ]] || invalid_args
        [[ ,$mock_up, != *,boot,* || ,$mock_up, != *,boot-open,* ]] || invalid_args
    fi

    if [[ $help == true ]]; then usage; return 0; fi

    local java=false java_bin major=null java_ok=false name
    local tool_names=(javac mvn node pnpm docker) tools=()
    if java_bin=$(type -P java 2>/dev/null); then
        java=true
        major=$(java_major "$java_bin") || major=null
        if [[ $major != null ]] && (( major >= 25 )); then java_ok=true; fi
    fi
    for name in "${tool_names[@]}"; do tools+=("$(installed "$name")"); done

    root=$(repo_root 2>/dev/null) || root=''
    local repo_names=(mugsun-boot mugsun-pc mugsun-app mugsun-cloud mugsun-skills) repos=()
    for name in "${repo_names[@]}"; do
        if [[ -n $root && $name == mugsun-boot && -f $root/pom.xml ]] ||
           [[ -n $root && $name != mugsun-boot && -d $root/../$name ]]; then
            repos+=(true)
        else
            repos+=(false)
        fi
    done

    local services=(postgres redis boot pc) paths=('' '' /actuator/health '')
    local ports=("$(port_or_default "${MUGSUN_DB_PORT-}" 5432)"
                 "$(port_or_default "${MUGSUN_REDIS_PORT-}" 6379)"
                 "$(port_or_default "${SERVER_PORT-}" 8080)"
                 "$(port_or_default "${VITE_PORT-}" 3006)")
    local states=() i ready=true healthy=false
    for i in "${!services[@]}"; do
        states+=("$(probe "${services[i]}" "${ports[i]}")")
        [[ ${states[i]} == up ]] || ready=false
    done
    local postgres=${states[0]} redis=${states[1]} boot=${states[2]} pc=${states[3]}
    [[ $boot == up ]] && healthy=true
    local commands required_env
    plan_startup
    print_report
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    set -u
    main "$@"
fi
