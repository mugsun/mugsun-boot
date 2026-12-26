# Mugsun Boot Helm Chart

面向生产环境的 `mugsun-boot` Kubernetes Helm Chart（`apiVersion: v2`，应用版本 `1.0.0`）。

## 安全与高可用基线

- **非 root 最小权限**：`runAsNonRoot: true`、`runAsUser: 10001`、`runAsGroup: 10001`、`fsGroup: 10001`、`allowPrivilegeEscalation: false`、`capabilities.drop: ["ALL"]`、`seccompProfile: RuntimeDefault`、`automountServiceAccountToken: false`。
- **只读根文件系统**：`readOnlyRootFilesystem: true`，仅为 `/tmp`、`/app/logs`、`/var/lib/mugsun/files` 挂载可写 `emptyDir` 或外部 PVC。
- **零明文密钥**：`values.yaml` 不包含任何口令与密钥；部署前须创建 Kubernetes Secret 并通过 `secrets.existingSecret`（或按 key 映射的 `secrets.secretEnv`）注入。
- **优雅启停与探针**：内置 `startupProbe` + `livenessProbe`（`/actuator/health/liveness`）与 `readinessProbe`（`/actuator/health/readiness`），配合 `preStop` 等待窗口、`terminationGracePeriodSeconds: 40` 以及 `maxUnavailable: 0` 零停机滚动升级。
- **弹性与可观测**：包含 `HorizontalPodAutoscaler`（CPU/内存弹性伸缩）、`PodDisruptionBudget`、`Ingress` 以及可选的 Prometheus Operator `ServiceMonitor`（抓取 `/actuator/prometheus`）。

## 1. 预先创建 Secret

先在宿主机使用仓库脚本 `scripts/gen-keys.sh --all` 生成国密密钥、文件签名密钥和管理员初始口令，再创建 Kubernetes Secret（请将 `<...>` 替换为真实随机值）：

```bash
kubectl create namespace mugsun

kubectl -n mugsun create secret generic mugsun-boot-secrets \
  --from-literal=JDBC_USERNAME='mugsun' \
  --from-literal=JDBC_PASSWORD='<强随机数据库口令>' \
  --from-literal=TRACK_JDBC_USERNAME='mugsun' \
  --from-literal=TRACK_JDBC_PASSWORD='<强随机数据库口令>' \
  --from-literal=REDIS_PASSWORD='<强随机Redis口令>' \
  --from-literal=MUGSUN_SM4_KEY='<32位hex/字符串SM4密钥>' \
  --from-literal=MUGSUN_SM4_INDEX_KEY='<独立盲索引密钥>' \
  --from-literal=MUGSUN_API_KEY='<32位API传输密钥>' \
  --from-literal=MUGSUN_SM2_PRIVATE_KEY='<64位hex SM2私钥>' \
  --from-literal=MUGSUN_SM2_PUBLIC_KEY='<SM2公钥>' \
  --from-literal=MUGSUN_SIGN_PRIVATE_KEY='<64位hex审计签名私钥>' \
  --from-literal=MUGSUN_SIGN_PUBLIC_KEY='<审计签名公钥>' \
  --from-literal=MUGSUN_FILE_SIGN_SECRET='<48位HMAC签名密钥>' \
  --from-literal=MUGSUN_INIT_PASSWORD='<强随机管理员初始口令>' \
  --from-literal=SMTP_USERNAME='unset' \
  --from-literal=SMTP_PASSWORD='unset' \
  --from-literal=SMS_AK='unset' \
  --from-literal=SMS_SK='unset'
```

## 2. 安装与升级

```bash
helm upgrade --install mugsun-boot ./deploy/k8s/helm/mugsun-boot \
  --namespace mugsun \
  --set external.jdbcUrl="jdbc:postgresql://pg.infra.svc.cluster.local:5432/mugsun" \
  --set external.trackJdbcUrl="jdbc:postgresql://pg.infra.svc.cluster.local:5432/mugsun_track" \
  --set external.redisHost="redis.infra.svc.cluster.local" \
  --set app.frontUrl="https://mugsun.example.com" \
  --set app.fileDomain="https://mugsun.example.com/api/file/" \
  --set ingress.host="mugsun.example.com" \
  --set ingress.tlsSecretName="mugsun-tls"
```

## 3. 常用配置项说明

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `modules.gis.enabled` | `true` | 控制 `MUGSUN_GIS_ENABLED`（地理信息模块开关） |
| `modules.track.enabled` | `true` | 控制 `MUGSUN_TRACK_ENABLED`（埋点模块开关） |
| `modules.ai.enabled` | `true` | 控制 `MUGSUN_AI_ENABLED`（AI 模块开关） |
| `logging.format` | `json` | 控制 `MUGSUN_LOG_FORMAT`（`json` 输出 ECS JSON 结构化日志，`plain` 输出纯文本） |
| `tracing.otlp.enabled` | `false` | 控制 `MUGSUN_OTLP_ENABLED`（OpenTelemetry OTLP 链路导出开关） |
| `tracing.otlp.endpoint` | `http://tempo.observability.svc.cluster.local:4318/v1/traces` | 控制 `MUGSUN_OTLP_ENDPOINT`（OTLP HTTP Traces 接收端点） |
| `timezone` | `Asia/Shanghai` | 控制 `TZ`（容器与 JVM 时区） |
| `app.trustedProxies` | `""` | 控制 `MUGSUN_OPENAPI_TRUSTED_PROXIES`，仅填 Ingress 精确网段 CIDR |
| `persistence.files.type` | `emptyDir` | 本地文件存储改为 `pvc` 并指定 `existingClaim`（多副本须 RWX；生产推荐 S3/MinIO/RustFS） |
| `serviceMonitor.enabled` | `false` | 集群安装 Prometheus Operator 后设为 `true`，自动抓取 `/actuator/prometheus` |

## 4. 开启 Prometheus ServiceMonitor 鉴权抓取

`/actuator/prometheus` 默认受 `ActuatorAuthFilter` 门控（需具备 `sys:monitor:list` 权限）。在启用 `ServiceMonitor` 时，先创建包含监控 Bearer Token 的 Secret，再通过 Helm 参数传入：

```bash
kubectl -n mugsun create secret generic mugsun-monitor-token \
  --from-literal=token='<拥有sys:monitor:list权限的监控令牌>'

helm upgrade --install mugsun-boot ./deploy/k8s/helm/mugsun-boot \
  --namespace mugsun \
  --set serviceMonitor.enabled=true \
  --set serviceMonitor.bearerTokenSecret.name=mugsun-monitor-token \
  --set serviceMonitor.bearerTokenSecret.key=token
```

## 5. 本地渲染检查

```bash
helm lint ./deploy/k8s/helm/mugsun-boot
helm template mugsun-boot ./deploy/k8s/helm/mugsun-boot --set serviceMonitor.enabled=true
```
