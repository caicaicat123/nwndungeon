# NWNDungeon 1.5.3 配置与工具接口

## 先选地图，再配怪物

每个副本使用一份 `plugins/NWNDungeon/dungeons/<id>.yml`。文件格式仍为 `schema-version: 2`。首次安装附带的 iron、gold、diamond 也是普通副本，可以编辑或禁用。升级不会把旧副本里的原版怪自动换成神话怪。

| 要改的内容 | 文件或工具 |
|---|---|
| 房间、波次、首领、金币、掉落 | NWNDungeon/dungeons/<id>.yml |
| 神话怪的血量、技能、装备、仇恨 | MythicMobs/Mobs/ 下的怪物定义及其引用的技能文件 |
| 模板地图地形、出生点、门、刷怪点、存档点、出口 | /nwd edit 及保存的模板世界、markers |
| 全局入口、体力、清理和性能 | NWNDungeon/config.yml |
| NWNDungeon 自有怪物模板 | NWNDungeon/mobs.yml，用于模板地图 |
| 旧服迁移 | /nwd migrate 会备份旧配置并转换，已有新版文件优先 |

## 一份可照抄的神话怪副本

先将这两只怪加入 MythicMobs 的 Mobs 目录，执行 `/mm reload`。内部 ID 区分大小写。

```yaml
LunarScout:
  Type: SKELETON
  Display: '巡月弓手'
  Health: 40
  Equipment:
    - BOW HAND
LunarCaptain:
  Type: HUSK
  Display: '月面卫队长'
  Health: 160
  Damage: 9
  Skills:
    - potion{type=SPEED;duration=100;level=1} @self ~onSpawn
```

然后保存下面的副本为 `NWNDungeon/dungeons/lunar_patrol.yml`。这个独立例子展示两种引用写法，可以与原版怪混编。

```yaml
schema-version: 2
id: lunar_patrol
kind: generated
name: '&b月面巡逻队'
icon: END_STONE
entrance:
  random-generation: false       # 调试完成后可开启新区块随机入口
  weight: 10                     # 相对权重，分母是当次所有可选入口的权重总和
settings:
  time-limit-minutes: 25
  max-concurrent-runs: 1
  stamina-cost: 25
  money-reward: 2000
rooms:
  - id: 1
    name: '&e前哨'                # 进关标题
    waves:
      - mobs: {ZOMBIE: 2, 'MM:LunarScout': 2}
  - id: 2
    name: '&c指挥舱'
    boss: true
    waves:
      - mobs: {'MYTHIC:LunarScout': 2}
boss:
  type: 'MM:LunarCaptain'
  guards: {'MM:LunarScout': 2}   # 与首领同时出场，全部清除后结算
rewards:
  supply-mode: independent
  supply:
    - {item: GOLDEN_CARROT, chance: 1, min: 8, max: 12}
  completion-mode: shared
  completion:
    - {item: FIREWORK_ROCKET, weight: 4, min: 16, max: 32}
    - {item: PHANTOM_MEMBRANE, weight: 1, min: 2, max: 4}
```

运行 `/nwd api check lunar_patrol` 核对磁盘文档与神话怪引用，再运行 `/nwd reload` 并新开一局。已有服只更新 JAR 时需要重启。未安装 MM 的服可以直接用原版类型，例如把首领改成以下配置，并将各波神话怪替换成 SKELETON。

```yaml
boss:
  type: HUSK
  name: '&c卫队长'
  guards: {SKELETON: 2}
  attributes: {health: 160, damage: 9, armor: 6, legacy-strength: false}
  equipment:
    mainhand: {item: IRON_AXE, enchants: {SHARPNESS: 2}}
  equipment-drop-chance: 0
```

## 两种地图的配置规则

- `generated` 按程序建图，`template` 使用编辑器保存的世界。两者的普通波、首领前置波、护卫和首领都接受 MM 引用。普通房间至少一波，每波最多 256 只。房间 ID 从 1 连续编号，只有末房写 `boss: true`，末房可用 `waves: []` 直接进入首领波。
- 模板地图先用编辑器建图并保存，再改生成文件的 rooms、boss、rewards。保留 world、entrance、markers、地图文件与已有 registry.yml。每个普通波次需要相应刷怪点。出生朝向由 markers.start-yaw 控制，-90 朝东、90 朝西。
- 神话怪使用 MM 5.x 的可战斗原版 Mob 载体。技能、仇恨、装备及血量在 MM 定义，血条读取实体实时生命值。插件追踪由波次登记的怪物。会删除、替换或跨世界传送本体的技能应单独测试，召唤物不会自动成为新的必杀目标。
- 原版首领需要 boss.attributes.health。其余支持 damage、movement-speed、armor、armor-toughness、knockback-resistance、legacy-strength。装备槽是 mainhand、offhand、helmet、chestplate、leggings、boots；显式 AIR 清空指定槽。
- 全局 generation.chance 为 400 时，每个符合条件的新区块有 1/400 机会尝试生成入口；抽中后才按各副本权重选取。模板地图自然入口还需要有效入口模板。
- 通关金币由服内经济命令 eco give 发放。共享通关箱使用 weight 和 min/max，可重复抽取。chance 表示入选候选池的概率。个人通关奖励用 completion-mode: personal 与 item、amount、chance；个人模式不使用 weight。[个人奖励规则](PERSONAL-REWARDS.md)
- 补给箱默认按权重抽选；supply-mode: independent 时，每项单独判定，chance: 1 为必出，数量可以是 min/max 或固定 amount。旧配置缺失奖励栏目时仍可回读 loot.yml。
- 顶层 enabled: false 可停用并遮蔽同 ID 的旧配置。/nwd delete 移除目录条目，模板世界移入回收站。空副本回收由 instance.empty-recycle-minutes 控制，默认 5 分钟。两个地图类型都接受每副本与全局并发限制。

## AI 工具接口 v1

生成 YAML 前，可对解析后的对象使用 [dungeon-v2.schema.json](dungeon-v2.schema.json) 做基础结构检查。连续房间编号、每波总数、实时怪物目录等约束由服务端检查。手册与 Schema 同时打包在 JAR 的 docs 目录。

控制台、RCON 或拥有 nwd.dev / nwd.admin 的玩家可调用。每次返回一个 JSON 对象，包含 apiVersion 和 ok；成功时取 data，失败时取 error。以下操作均为只读。

| 命令 | 返回内容 |
|---|---|
| nwd api status | 插件版本、配置格式版本、MM 连接状态、操作列表 |
| nwd api mobs [页码] | MM 注册的内部 ID，按名称排序，每页 20 个 |
| nwd api resolve MM:LunarScout | 该引用的大小写 ID 和可用于副本战斗的实体类型 |
| nwd api dungeons [页码] | 磁盘上 v2 副本的 ID，含停用项 |
| nwd api check lunar_patrol | 文档结构、启用状态以及各 MM 引用的载体 |

列表数据含 page、pageSize、total、ids，页码从 1 开始。check 读取磁盘上的 v2 目录，目录中其他损坏文档也会报告错误。它检查配置结构及显式 MM 引用；地图落脚点、技能执行、奖励和实际通关仍需开局验证。

其他 Bukkit 插件可在主线程调用 `DungeonTools.inspect(YamlConfiguration)` 对内存草稿进行同样检查，成功返回 Map，失败抛出运行时异常；用 `MythicMobsSupport.available()`、`mobIds()`、`type("MM:LunarScout")` 查询连接、目录与载体。调用方在 plugin.yml 声明依赖 NWNDungeon。外部工具优先使用上表的版本化命令，无需直接访问 Java 运行时。
