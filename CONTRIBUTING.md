# 贡献指南

本仓库的贡献流程以账号默认指南为准（中文）：

**[贡献指南](https://github.com/mugsun/.github/blob/main/CONTRIBUTING.md)** · [English](https://github.com/mugsun/.github/blob/main/CONTRIBUTING_EN.md)

安全漏洞请按 [SECURITY.md](https://github.com/mugsun/.github/blob/main/SECURITY.md) 私密报告，不要公开开 Issue。

## 本仓要点

- 默认分支：`main`
- 提交信息：Conventional Commits，主题中文；详见 [`.github/COMMIT_CONVENTION.md`](./.github/COMMIT_CONVENTION.md)（若存在）
- 变更记录：见 [CHANGELOG.md](./CHANGELOG.md)
- 文档：[docs.mugsun.com](https://docs.mugsun.com/)
- 后端参考实现；依赖 `mugsun-core` 发布版 `1.0.0`（在 Maven Central 上，不用先装）
- 本地：Docker Compose 起依赖 → Maven 启动应用，详见 README

## 数据库迁移

每套库仅保留一份单基线脚本（主库六套方言各一份 `V1__baseline.sql`，埋点库两套方言各一份 `T1__baseline.sql`）。

- 已发布的 Flyway 迁移（清单见 `db/RELEASED-0.2.sha256`）不可修改，CI 会校验哈希。
- 后续版本结构变更请新增 `Vn__*.sql`（六套方言同号），并在发版时把新迁移追加进清单。

详见 `mugsun-boot-core/src/main/resources/db/migration/README.md`。
