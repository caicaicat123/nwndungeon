# NWNDungeon 1.5.3 预览版：MythicMobs 神话怪物适配与 AI 辅助关卡编写

当前推荐正式版仍为 1.5.1。1.5.3 是开发预览，不建议直接替换生产服。

- **MythicMobs 适配**：程序地图与模板地图的波次可混排原版怪物和神话怪物，支持 `MM:内部ID`，兼容原有 `MYTHIC:内部ID`。MythicMobs 为可选依赖，不随本插件分发。
- **适合用 AI 辅助写关卡**：给工具新版 YAML 手册、JSON Schema 和怪物目录，即可按结构起草波次、首领和奖励。使用管理员只读命令查询能力、怪物目录、检查副本引用；AI 不内置于插件。
- **安装**：备份旧 JAR 和 `plugins/NWNDungeon/`，在测试服停服替换 JAR 后重新启动。先校验实际的 MythicMobs 依赖和 ID，再试玩至少一局。不要仅靠 `/nwd reload` 更新插件代码。

详细参考：[配置文档](CONFIG-V2.md) · [JSON Schema](dungeon-v2.schema.json) · [官网](https://nwbbs.cn/plugins/dungeon/)。本发布不含第三方插件本体、私人地图或测试服运行数据。
