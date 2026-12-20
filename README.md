# SNMP Collector 1.3.3 使用手册

在 Windows 或 Linux 上通过命令行定时读取多台设备的 SNMPv2c 和 SNMPv3 数据。默认每 300 秒采集一次，按 **设备名称_IP_采集时间** 同时生成 TXT、JSON 和 Excel 文件。

[快速开始](#quick) · [GET、WALK 与 GETBULK](#walk) · [华三配置](#h3c) · [目录结构](#files) · [命令行](#cli) · [配置参数](#params) · [六种命名方式](#names) · [多设备示例](#examples) · [凭据保护](#vault) · [输出和排错](#output)

> 从旧版升级时，先备份配置，在新目录解压。复用旧 defaults.toml 时将 by 改为 "name_ip"，timestamp 改为 true，并检查设备文件是否单独覆盖了这两个值。不要覆盖生产凭据。

## 1.3.3 输出字段开关

TXT、JSON、Excel 共用以下八个开关。未设置的字段默认显示。设备文件逐项覆盖 defaults.toml，设备未写的开关继承公共设置。参数放在 [oids] 和 [walk] 前，修改后重启。请使用布尔值，不加引号。

**从 1.3.2 升级**时旧 defaults.toml 里显式设置的 false 仍然有效。要恢复全部字段，请删除相应设置或改为 true。GET 默认八列，启用 WALK 时再增加 index 和 label。metric 和 value 始终保留。

以下为最精简的示例（全部关闭），可以直接放在设备配置文件顶部。

```toml
include_time = false   # 记录时间，与文件名 timestamp 无关
include_ip = false     # IP 列，采集目标 ip 仍必填
include_vendor = false # 厂商
include_name = false   # 设备名称
include_oid = false    # 完整实例 OID
include_status = false # OK、unavailable、INVALID
include_index = false  # WALK 实例后缀
include_label = false  # WALK 关联的实体或接口名称
```

```text
metric	value
CPU使用率	3
内存使用率	61
```

WALK 遍历多个接口时建议保留 include_index 或 include_label，避免同名指标无法区分。隐藏列不会改变采集、文件命名、控制台提示或退出码。隐藏状态后无效温度 65535 仍然保留。不可读值在 JSON 中为 null，在 TXT 和 Excel 中为空。

## 1.3.1 输出目录选择

默认保留旧目录结构。在 defaults.toml 或 devices/core01.toml 顶层（任何表头之前）设置 `device_dir = false`，已有该键时直接修改。命令行优先于设备配置，设备配置优先于公共配置。变更配置需重启，不会搬移历史文件。

| 选项 | 以 core01.toml、按 IP 覆盖为例 |
|---|---|
| device_dir = true 或 --device-dirs | output/core01/192.0.2.10.txt |
| device_dir = false 或 --flat | output/192.0.2.10.txt |

```bash
java -jar snmp-collector.jar --device core01 --once --flat
java -jar snmp-collector.jar --out ./data --device-dirs
```

两个命令行目录开关互斥。平铺建议按 name_ip 加时间命名。无时间戳时，同一程序进程会阻止不同设备 ID 写入同名同格式文件。不同进程或重新启动后不共享记录，仍会覆盖同名旧文件。

<a id="walk"></a>
## SNMP GET、WALK 与 GETBULK 使用详解

**要采集所有接口，把列 OID 写进 `[walk]`，然后照常运行 `--once`。** 无需添加 `--walk` 命令行参数。V1.2 用户需要同时更新 JAR 和 lib/。仅含 `[oids]` 的配置默认输出八列。

[WALK 遍历哪一位？](#walk-index) · [选择查询方式](#methods) · [华三完整配置](#h3c) · [切换 GETNEXT](#bulk) · [输出示例](#results) · [故障排查](#trouble)

<a id="methods"></a>
### A. 选择查询方式

| 目标 | 配置位置 | OID 写法 | 返回范围 |
|---|---|---|---|
| 查询设备名称 | `[oids]` | `1.3.6.1.2.1.1.5.0` | 一个标量实例 |
| 查询接口索引 5 的接收计数 | `[oids]` | `1.3.6.1.2.1.31.1.1.1.6.5` | 一个接口 |
| 查询全部可读接口的接收计数 | `[walk]` | `1.3.6.1.2.1.31.1.1.1.6` | 每个实例一行，索引可不连续 |

<a id="walk-index"></a>
#### WALK 到底遍历哪一位？

**配置中的整个 OID 都固定，变化的是它后面的索引。** 例如下列两条配置中，末尾的 `6` 表示累计接收字节，`10` 表示累计发送字节。遍历接收列时，程序不会把 `6` 改成 `7`，也不会跳到发送列继续保存数据。

```toml
[walk]
"累计接收字节" = "1.3.6.1.2.1.31.1.1.1.6"
"累计发送字节" = "1.3.6.1.2.1.31.1.1.1.10"
```

假设设备有两个可读接口，索引分别为 5 和 17。下表用粗体标出设备返回的索引。实际配置只写上面两条列 OID，不加星号、末尾点或索引。

| 固定列 | 返回的完整 OID | 导出的 index | 含义 |
|---|---|---|---|
| 接收 .6 | 1.3.6.1.2.1.31.1.1.1.6.**5** | 5 | 索引 5 的累计接收字节 |
| 接收 .6 | 1.3.6.1.2.1.31.1.1.1.6.**17** | 17 | 索引 17 的累计接收字节 |
| 发送 .10 | 1.3.6.1.2.1.31.1.1.1.10.**5** | 5 | 索引 5 的累计发送字节 |
| 发送 .10 | 1.3.6.1.2.1.31.1.1.1.10.**17** | 17 | 索引 17 的累计发送字节 |

程序按设备返回的 OID 向后读取，索引可以直接从 5 跳到 17。要确认索引 5 对应哪个物理端口，请在同一个 `[walk]` 表中加入下方案例的“接口名称”一行，再查看导出的 `label`。

**写到哪一级，决定返回范围。** 以接收字节为例，下表省略共同前缀 `1.3.6.1.2.1.31.1.1`。

| 写法 | 结果 |
|---|---|
| `[oids]` 下以 `.1.6.5` 结尾 | 精确读取索引 5 的接收计数 |
| `[walk]` 下以 `.1.6` 结尾 | 遍历所有可读接口的接收计数，推荐 |
| `[walk]` 下以 `.1.6.5` 结尾 | 从该实例之后开始找其下级节点，叶子实例通常没有下级，可能返回 unavailable |
| `[walk]` 下以 `.1` 结尾 | 遍历整个表项下的可读列，返回量更大，index 会包含列号，如 6.5 |

**复合索引也会完整保留。** 例如配置根为 `1.3.6.1.2.1.4.22.1.2`，返回 `1.3.6.1.2.1.4.22.1.2.5.192.0.2.10` 时，导出的 index 为 `5.192.0.2.10`。这条示例由接口索引 5 和一个 IPv4 地址组成。

#### 可直接使用的 GET 和 WALK 示例

以下两个例子任选其一，单独保存为 `devices/core01.toml`。替换示例地址，并在公共凭据中配置 `office` 组。独立认证见第 4.4 节。普通参数放在第一个表头之前，中文指标名要加引号。

**仅 GET**，适合已知实例。

```toml
enabled = true
ip = "192.0.2.10"
credential = "office"
inherit_oids = false

[oids]
"设备名称" = "1.3.6.1.2.1.1.5.0"
"索引5累计接收字节" = "1.3.6.1.2.1.31.1.1.1.6.5"
```

**仅 WALK**，适合首次核对接口。列 OID 末尾不用加实例索引、.0 或通配符。

```toml
enabled = true
ip = "192.0.2.10"
credential = "office"
inherit_oids = false
by = "ip"

[walk]
"接口名称" = "1.3.6.1.2.1.31.1.1.1.1"
"累计接收字节" = "1.3.6.1.2.1.31.1.1.1.6"
"累计发送字节" = "1.3.6.1.2.1.31.1.1.1.10"
```

`inherit_oids = false` 同时关闭公共 GET 和 WALK 列表。省略时按表和指标名合并，设备同名键优先。同一列配置多个别名只遍历一次，输出保留各别名。即使只配 WALK，按名称命名且未指定 name 时也会额外 GET sysName。

<a id="h3c"></a>
### B. 华三交换机完整示例，混合 GET 与 WALK

下面示例对应 [devices/h3c-walk.toml](devices/h3c-walk.toml)。模板默认关闭，以下示例已启用。沿用旧配置时，保留原地址和认证字段，删除原测试指标段，把 `inherit_oids` 改成 false，再复制以下两个表。每个表头只写一次。

```toml
enabled = true
ip = "192.0.2.10"
vendor = "H3C"
credential = "office"
by = "name_ip"
timestamp = true
formats = ["txt", "json", "xlsx"]
interval = 60
inherit_oids = false
max_repetitions = 10
walk_limit = 4096

[oids]
"设备名称" = "1.3.6.1.2.1.1.5.0"
"设备描述" = "1.3.6.1.2.1.1.1.0"
"设备运行时间" = "1.3.6.1.2.1.1.3.0"
"接口数量" = "1.3.6.1.2.1.2.1.0"

[walk]
"实体名称" = "1.3.6.1.2.1.47.1.1.1.1.7"
"实体描述" = "1.3.6.1.2.1.47.1.1.1.1.2"
"CPU使用率" = "1.3.6.1.4.1.25506.2.6.1.1.1.1.6"
"内存使用率" = "1.3.6.1.4.1.25506.2.6.1.1.1.1.8"
"内存总量（字节）" = "1.3.6.1.4.1.25506.2.6.1.1.1.1.10"
"温度（°C）" = "1.3.6.1.4.1.25506.2.6.1.1.1.1.12"
"接口名称" = "1.3.6.1.2.1.31.1.1.1.1"
"接口描述" = "1.3.6.1.2.1.2.2.1.2"
"接口管理状态" = "1.3.6.1.2.1.2.2.1.7"
"接口运行状态" = "1.3.6.1.2.1.2.2.1.8"
"累计接收字节" = "1.3.6.1.2.1.31.1.1.1.6"
"累计发送字节" = "1.3.6.1.2.1.31.1.1.1.10"
```

保存为 `devices/core01.toml` 后，进入解压根目录，先检查配置，再联网采集。使用其他文件名时把 core01 换成文件名去掉 .toml 的部分。

```bash
java -jar snmp-collector.jar --device core01 --check
java -jar snmp-collector.jar --device core01 --once
```

查看 `output/core01/`。先确认实体名称、接口名称与索引，再查看相同索引的温度和计数器。要每 60 秒持续采集，去掉 `--once`。源码构建用户在仓库根目录将命令中的 JAR 路径改为 `target/snmp-collector.jar`。

<a id="bulk"></a>
### C. GETBULK 分页和 GETNEXT 兼容模式

WALK 从指定列开始，沿递增 OID 查询，到达列外或表尾即停止。GETBULK 一次可返回多行。单列有 48 行时，批量值设为 10 仍会继续翻页，直到遍历结束。

| 顶层参数 | 默认值 | 调整建议 |
|---|---|---|
| max_repetitions | 10 | 1 至 100，每次请求的最大重复数。设为 0 强制 GETNEXT 逐条读取 |
| walk_limit | 4096 | 1 至 100000，每个根 OID 允许的最大行数，超过后本轮不写文件 |

遇到 tooBig 或空批次时程序会减半批量值，直至改用 GETNEXT。超时不会自动切换。若怀疑设备不兼容 GETBULK，在设备文件的第一个表头之前将原参数改为 `max_repetitions = 0`，重启后再次单次采集。

<a id="results"></a>
### D. 怎样看输出

配置 WALK 时，三种格式默认追加 `index` 和 `label`。以下为八个 include 开关全部开启时同一条模拟记录的三种展示，示例索引不代表实际端口编号。

**TXT** 使用制表符分隔。

```text
time	ip	vendor	name	metric	oid	status	value	index	label
2026-12-20T15:40:44+08:00	192.0.2.10	H3C	Core	累计接收字节	1.3.6.1.2.1.31.1.1.1.6.5	OK	123456	5	GE1/0/1
```

**JSON** 为对象数组，计数器和索引保留为字符串。

```json
[
  {
    "time": "2026-12-20T15:40:44+08:00",
    "ip": "192.0.2.10",
    "vendor": "H3C",
    "name": "Core",
    "metric": "累计接收字节",
    "oid": "1.3.6.1.2.1.31.1.1.1.6.5",
    "status": "OK",
    "value": "123456",
    "index": "5",
    "label": "GE1/0/1"
  }
]
```

**Excel** 的 SNMP 工作表可按 label 筛选。下表节选后六列，并补充两条模拟记录。

| metric | oid | status | value | index | label |
|---|---|---|---|---|---|
| 累计接收字节 | 1.3.6.1.2.1.31.1.1.1.6.5 | OK | 123456 | 5 | GE1/0/1 |
| 累计发送字节 | 1.3.6.1.2.1.31.1.1.1.10.5 | OK | 456789 | 5 | GE1/0/1 |
| 温度（°C） | 1.3.6.1.4.1.25506.2.6.1.1.1.1.12.1 | INVALID | 65535 | 1 | Chassis |

- **index** 是完整 OID 去掉所配置列根后的后缀。GET 行此列为空。不要把索引 5 直接当作物理端口 5。
- **label** 来自同轮查询。接口优先取 ifName，缺失时取 ifDescr。华三实体优先取 entPhysicalName，再取 entPhysicalDescr。名称与描述列需一同配置，程序按对应表的索引关联。实体索引与接口索引分开处理。
- **value** 保留原值。接收和发送字节是累计计数，不能直接按 Mbps 读取。华三温度 65535 标为 INVALID，零值仍保留。程序不会自动指定哪一行代表主板。

<a id="trouble"></a>
### E. WALK 故障排查

| 现象 | 建议操作 |
|---|---|
| 没有 index 和 label 列 | 确认运行 1.3 JAR，检查设备 ID 和小写 [walk] 表头，修改后重启 |
| 某一列 unavailable | 检查是否误加实例索引，核对型号支持和 SNMP 读取视图。部分空列仍写文件，--once 返回 1 |
| 有数据但 label 为空 | 保留模板中的名称与描述列，检查这些列是否有相同索引的可读值 |
| 温度为 65535 | 查找同列其他实体的有效温度。INVALID 仅计数，本身不会使 --once 返回 1 |
| TIMEOUT 或 v3 REPORT | 先用 GET 单独验证连通性和认证。仅批量读取超时时可尝试减小重复数或切换 GETNEXT |
| 超出 walk_limit 或索引未递增 | 检查根 OID 是否过宽。确认行数合理再调大上限。程序会中止本轮，保留上一轮文件 |

开发者可用 `python test_walk.py` 进行本地回归测试，依赖同 test.py。测试使用回环 UDP 16163 模拟 v2c 和 v3 SHA/AES128 设备，覆盖分页、稀疏索引、三种导出和超限保护。

<a id="quick"></a>
## 1. 从解压到第一次采集

使用 Java 21，完整解压并进入包含 snmp-collector.jar 的目录。运行发行包无需 Maven 或 Python。以下步骤假设当前目录尚无 credentials.toml。

### 1.2 准备凭据

Windows PowerShell 中先通过文件夹的“属性 → 安全 → 高级”限制访问，仅保留采集账号和必要的系统管理账号。再执行以下命令。

```powershell
java -version
Copy-Item -Path .\credentials.example.toml -Destination .\credentials.toml
notepad.exe .\credentials.toml
```

Linux 下以采集账号执行以下命令。

```bash
java -version
umask 077
cp -n credentials.example.toml credentials.toml
chmod 600 credentials.toml
vi credentials.toml
```

使用 v3 时在 office 组填写设备的用户名、认证和加密口令。使用 v2c 时填写 legacy 组的只读团体字。只需填写实际使用的组。不要把口令写在命令行。

### 1.2 启用一台设备

所有模板默认关闭。将 devices/huawei.toml 的内容替换为下例，换成实际管理 IP。下例假设已配置 office 组。

```toml
enabled = true
ip = "192.0.2.10"
vendor = "Huawei"
name = "HW-Core"
credential = "office"
```

### 1.3 验证后开始运行

```bash
java -jar snmp-collector.jar --check
java -jar snmp-collector.jar --device huawei --once
```

第一条命令应显示“已启用 1 台”。第二条命令会联网，成功后请查看 output/huawei/ 下的结果。确认数据正确后运行以下命令持续采集，按 Ctrl+C 停止。

```bash
java -jar snmp-collector.jar
```

<a id="files"></a>
## 2. 程序目录结构

下表以解压根目录为基准。程序目录和配置根目录可以分开，使用 --config 指定后，标为“配置”的文件与目录都从该位置读取。

| 路径 | 类别 | 作用 |
|---|---|---|
| snmp-collector.jar | 运行 | 命令行入口 |
| lib/ | 运行 | SNMP4J、TOML、Excel 等依赖，保留在 JAR 旁边 |
| defaults.toml | 配置 | 公共参数和默认 OID |
| credentials.example.toml | 模板 | 首次使用时复制，程序不会直接加载该模板 |
| credentials.toml | 配置 | 可选公共明文凭据文件 |
| credentials.enc | 配置 | 可选密文，与明文二选一 |
| devices/ | 配置 | 每台设备一个 .toml，只扫描这一层 |
| devices/huawei.toml、h3c.toml、hillstone.toml | 模板 | 华为、华三、山石示例，继承公共凭据组 |
| devices/v2c.toml | 模板 | 引用 legacy 组的 v2c 示例 |
| output/ | 运行生成 | 默认每个设备 ID 一个子目录，可用 --out 改位置 |
| src/Walker.java | 开发 | GET、GETBULK 和 GETNEXT、索引映射和温度检查 |
| src/Main.java | 开发 | 参数解析、配置合并、SNMP 请求、命名与调度 |
| src/Vault.java | 开发 | 凭据加载、权限检查和加解密 |
| src/Export.java | 开发 | 三种文件格式及临时文件替换 |
| pom.xml | 开发 | Maven 构建描述 |
| test.py、testenc.py | 测试 | 本地模拟采集、跨语言密文互通检查 |
| README.md | 文档 | 本使用手册 |

**设备 ID 与设备名称可以不同。** 文件 devices/core01.toml 的 ID 为 core01，命令用 --device core01，输出目录为 output/core01/。其中的 name = "HW-Core" 决定文件名里的设备名称。修改配置文件名会改变输出目录。

<a id="cli"></a>
## 3. 命令行参数

| 参数 | 默认行为 | 用途 |
|---|---|---|
| --help | 不显示帮助 | 打印参数列表后退出 |
| --config DIR | 当前工作目录 | 指定含 defaults.toml、devices 和凭据的根目录 |
| --flat | 依配置 | 全部选中设备直接写入输出根目录 |
| --device-dirs | 依配置 | 强制按设备 ID 建子目录 |
| --out DIR | 配置根目录下的 output | 指定输出根目录，与目录模式独立 |
| --device ID | 所有启用设备 | 精确匹配不带 .toml 的文件名，区分大小写，不会强制启用设备 |
| --check | 不单独检查 | 加载凭据并检查启用设备的主要参数，不测试网络和写入权限 |
| --once | 周期运行 | 每台选中设备采集一次后退出 |
| --encrypt | 不生成密文 | 读取明文并创建 credentials.enc，随后退出 |

相对路径基于启动命令时的工作目录。路径包含空格时加双引号。--encrypt、--check、--once 建议分开执行，程序按此顺序优先处理。

```powershell
java -jar snmp-collector.jar --config "D:\SNMP Config" --out "D:\SNMP Data" --device core01 --once
```

```bash
java -jar snmp-collector.jar --config /etc/snmp-collector --out /var/lib/snmp-collector
```

程序启动即采集，同一设备不重叠运行。并发上限为 8 台。每次请求超时 3 秒，重试 1 次。耗时超出周期会跳过错过的周期。上述并发和超时值在 1.3 中固定。修改配置后需重启。

<a id="params"></a>
## 4. 配置参数参考

配置使用 UTF-8 TOML。普通参数写在 [oids] 前面，否则会被当作指标。布尔值 true、false 和整数不加引号。设备参数优先于 defaults.toml，公共配置优先于代码内置值。enabled 只从设备文件读取。

### 4.1 随包 defaults.toml

```toml
credential = "office"
interval = 300
port = 161
formats = ["txt", "json", "xlsx"]
by = "name_ip"
timestamp = true

[oids]
sysName = "1.3.6.1.2.1.1.5.0"
sysDescr = "1.3.6.1.2.1.1.1.0"
sysUpTime = "1.3.6.1.2.1.1.3.0"
ifNumber = "1.3.6.1.2.1.2.1.0"
```

### 4.2 设备及公共参数

| 参数 | 类型 | 默认或要求 | 说明 |
|---|---|---|---|
| enabled | 布尔 | 省略时 true，模板显式 false | 建议新设备调试前先关闭 |
| ip | 字符串 | 必填 | 设备管理 IPv4 或 IPv6 地址，端口单独设置 |
| port | 整数 | 161 | UDP 端口，1 至 65535 |
| vendor | 字符串 | 空 | 输出中的厂商标签，不会自动加载私有 MIB |
| name | 字符串 | 空 | 自定义设备名称，自动取名规则见第 5 节 |
| credential | 字符串 | 随包 office | 指定公共凭据组，设备已配齐认证时可省略 |
| interval | 整数 | 300 | 秒，至少 1 |
| formats | 字符串数组 | 随包三种全开 | 合并后必填，非空，仅接受 txt、json、xlsx，设备数组整体替换公共数组 |
| by | 字符串 | name_ip | name_ip、name 或 ip |
| device_dir | 布尔 | true | false 时直接写到输出根目录 |
| timestamp | 布尔 | true | 追加时间，false 时替换同名文件 |
| inherit_oids | 布尔 | true | false 只读取本设备配置的指标 |
| [oids] | TOML 表 | 与 [walk] 合计至少一项 | 指标名映射到数字实例 OID，设备同名键覆盖公共键 |

### 4.3 凭据组参数

每个表名都是自定义组名。多台设备可引用同一组。以下占位文字须在本地替换，组名与设备中的 credential 保持一致。

```toml
[office]
version = "3"
user = "monitor"
auth = "SHA256"
auth_password = '替换为设备认证口令'
priv_password = '替换为设备加密口令'

[legacy]
version = "2c"
community = '替换为只读团体字'
```

| 字段 | 适用版本 | 取值 |
|---|---|---|
| version | 全部 | 字符串 "3" 或 "2c" |
| user | v3 | 非空用户名 |
| auth | v3 | 默认 SHA256，可选 SHA 表示 SHA-1 |
| auth_password | v3 | 认证口令，至少 8 个字符 |
| priv_password | v3 | 加密口令，至少 8 个字符 |
| community | v2c | 非空只读团体字 |

v3 固定为 authPriv 和 AES128。v2c 没有传输加密，建议限制管理网络和采集源地址。文件加密只保护本地凭据。Java 版不读取旧版环境变量口令。

### 4.4 设备认证优先级（1.2 新增）

认证字段直接写在 devices/设备ID.toml 顶层，放在 [oids] 之前。程序先按 credential 选择公共组，再用设备字段逐项覆盖。未填写的字段继续继承；显式空字符串会报错。没有对应组或没有公共文件时，启用的设备须能独立完成认证。缺少必填项时启动检查会指出设备和字段。defaults.toml 仍需保留。

| 设备配置 | 实际行为 |
|---|---|
| 无认证字段 | 使用所选 credentials.toml 或 credentials.enc 中的组 |
| 只填部分字段 | 优先使用本地字段，同版本的其他字段来自公共组 |
| 设备指定另一版本 | 不跨版本继承用户名、口令和团体字 |
| 没有公共文件 | 逐台指定 version 和必填凭据，v3 的 auth 省略时为 SHA256 |
| 已有 credentials.enc | 启动仍会解锁公共文件，设备字段优先，明密文不能共存 |

**独立 H3C v3 示例**，将空值替换为实际值。AES128 固定，无需配置 priv。文件中的 name、interval、formats 等仍按原规则设置。

~~~toml
enabled = true
ip = "192.0.2.10"
vendor = "H3C"
version = "3"
user = "monitor"
auth = "SHA"
auth_password = ''
priv_password = ''
~~~

**独立 v2c 示例**，填写只读团体字，不要添加 v3 的 user 等字段。

~~~toml
enabled = true
ip = "192.0.2.11"
version = "2c"
community = ''
~~~

**只覆盖一个字段**，以下设备沿用 office 组的用户名和两个口令，将认证算法换成 SHA。

~~~toml
enabled = true
ip = "192.0.2.12"
credential = "office"
auth = "SHA"
~~~

**注意** --encrypt 只处理 credentials.toml，设备文件中的密码仍为明文。Linux 建议 chmod 600 限制设备文件，Windows 请限制 ACL。生产配置放到仓库外的目录，用 --config 指定，切勿提交真实设备口令。修改后重启。可用 python test_credentials.py 执行离线优先级检查。

<a id="names"></a>
## 5. 六种命名方式

假设配置文件为 devices/core01.toml，名称为 HW-Core，IP 为 192.0.2.10。以下文件均保存在 output/core01/，JSON 与 Excel 只更换扩展名。

| by | timestamp | 文件名示例 | 保存行为 |
|---|---|---|---|
| **name_ip** | **true** | HW-Core_192.0.2.10_20261220_153025_123456.txt | **默认，保留历史** |
| name_ip | false | HW-Core_192.0.2.10.txt | 覆盖同名文件 |
| name | true | HW-Core_20261220_153025_123456.txt | 保留历史 |
| name | false | HW-Core.txt | 覆盖同名文件 |
| ip | true | 192.0.2.10_20261220_153025_123456.txt | 保留历史 |
| ip | false | 192.0.2.10.txt | 覆盖同名文件 |

例如只让某台设备按名称和 IP 覆盖保存，在该设备的 [oids] 之前写入以下两行。

```toml
by = "name_ip"
timestamp = false
```

- 名称优先取手填 name。按名称命名且未手填时，即使指标列表未包含 sysName，也会额外请求该 OID。名称为空或该实例不可读时回退到 IP，不重复拼接 IP。请求超时会使本轮失败。
- 文件名时间取采集机完成读取时的本地时间，格式 yyyyMMdd_HHmmss_SSSSSS。最后六位为秒的小数部分。三个格式共用同一个时间。
- 名称中的空格、斜杠等替换为下划线，去掉首尾点，名称部分最多保留 60 个 Java 字符单元。IPv6 冒号替换为下划线。
- 覆盖只作用于同一路径。设备更名、换 IP 或切换规则可能留下旧文件。保留历史时程序不会自动清理磁盘。

<a id="examples"></a>
## 6. 多设备和 OID 示例

以下两台设备可以并行运行，使用第 4 节的公共配置与凭据组。

### 6.1 华三交换机，每分钟采集公共指标并增加两个实例

保存为 devices/h3c-core.toml。沿用默认名称和 IP 加时间，输出三种文件。

```toml
enabled = true
ip = "192.0.2.11"
vendor = "H3C"
credential = "office"
interval = 60

[oids]
sysLocation = "1.3.6.1.2.1.1.6.0"
ifDescr1 = "1.3.6.1.2.1.2.2.1.2.1"
```

### 6.2 山石防火墙，每两分钟仅更新一个 JSON

保存为 devices/fw01.toml。输出文件为 output/fw01/192.0.2.12.json。

```toml
enabled = true
ip = "192.0.2.12"
vendor = "Hillstone"
credential = "legacy"
interval = 120
formats = ["json"]
by = "ip"
timestamp = false
inherit_oids = false

[oids]
sysName = "1.3.6.1.2.1.1.5.0"
sysUpTime = "1.3.6.1.2.1.1.3.0"
```

[oids] 使用精确 GET。遍历请使用 [walk]。标量通常带 .0，表项应提供完整索引。示例 ifDescr1 假设接口索引为 1，实际索引须向设备确认。CPU、内存、温度等私有指标需按型号和固件的 MIB 填写。

<a id="vault"></a>
## 7. 明文与加密凭据

**无人值守运行**可采用独立低权限账号和受限的 credentials.toml。支持 POSIX 权限的文件系统上，程序会拒绝组或其他用户有权限的明文文件。Windows 需自行检查 ACL。配置目录、备份和采集结果也应限制访问。

**交互解锁**适合人工启动。程序兼容 Python 版的 scrypt 和 Fernet 凭据格式。

1. 先用 --check 验证明文配置，并安全备份原件。
2. 执行下方命令，在终端两次输入相同的主口令，至少 12 个字符。
3. 程序生成 credentials.enc，保留原明文。把明文移出配置根目录，妥善保管。两者共存会拒绝启动。
4. 再执行 --check 和 --once 验证。每次启动输入一次主口令，后续采集周期无需再次输入。程序不提供找回主口令功能。

```bash
java -jar snmp-collector.jar --encrypt
```

更换口令时，在另一个受保护目录编辑备份的 credentials.toml，用 --config 指向该目录执行 --encrypt。保留原密文备份，验证新配置后再切换。程序拒绝直接覆盖已有密文。

<a id="output"></a>
## 8. 结果格式、故障处理和退出码

TXT 使用带 BOM 的 UTF-8 和制表符分隔，含表头。JSON 为对象数组，XLSX 在 SNMP 工作表中按文本写入，避免长计数器丢失精度。

| 字段 | 含义 | 示例 |
|---|---|---|
| time | 带时区偏移的采集时间 | 2026-12-20T15:30:25.123456+08:00 |
| ip | 设备管理地址 | 192.0.2.10 |
| vendor | 厂商标签 | Huawei |
| name | 设备名称或回退值 | HW-Core |
| metric | 指标配置键 | sysName |
| oid | 数字实例 OID | 1.3.6.1.2.1.1.5.0 |
| status | 可选读取状态 | OK、INVALID 或 unavailable |
| value | 返回值，TimeTicks 单位为百分之一秒 | HW-Core |

完整字段 TXT 示例（八个 include 开关均为 true），列之间为实际制表符。

```text
time	ip	vendor	name	metric	oid	status	value
2026-12-20T15:30:25.123456+08:00	192.0.2.10	Huawei	HW-Core	sysName	1.3.6.1.2.1.1.5.0	OK	HW-Core
2026-12-20T15:30:25.123456+08:00	192.0.2.10	Huawei	HW-Core	sysUpTime	1.3.6.1.2.1.1.3.0	OK	8640000
```

**覆盖模式需特别注意部分成功。** 部分实例不可读时仍会写入结果并覆盖旧文件，对应值在 JSON 中为 null，TXT 和 Excel 中为空。所有配置项不可读或请求超时时，本轮不写文件。每种格式单独替换，磁盘写入异常时可能只有部分格式更新。

--once 全部成功返回 0，任一设备失败或存在不可读指标返回 1。启动异常也会返回非零值。持续模式会在下一周期重试。可用 PowerShell 的 $LASTEXITCODE 或 Bash 的 $? 查看上条命令退出码。

| 现象 | 优先检查 |
|---|---|
| --check 显示 0 台 | 模板默认关闭，检查 enabled 和 --config。未指定 --device 时，0 台也可以通过检查 |
| 没有匹配的启用设备 | --device 填文件名去掉扩展名，检查大小写 |
| 找不到 defaults.toml 或 devices | 切换工作目录或显式传入 --config |
| 缺少凭据组 | 对照 credential 和组名，确认已复制模板 |
| 超时、认证失败或 v3 REPORT | 检查 IP、UDP 端口、来源 ACL、版本、认证算法和口令 |
| 单项 unavailable | 检查 OID 的 .0、表索引以及设备上的只读视图 |
| 文件名仍按旧规则 | 检查设备文件的 by 和 timestamp 是否覆盖公共配置 |
| Excel 无法覆盖 | 关闭打开该工作簿的应用，并检查输出目录写权限 |

## 9. 源码构建和本地测试

发行包可直接运行。修改源码后可用 JDK 21 和 Maven 在 pom.xml 所在目录执行 mvn package，部署时保留 target/snmp-collector.jar 和 target/lib/，并另行提供配置根目录。

可选测试脚本在发行包根目录运行。test.py 使用本机回环 UDP 16161 模拟两种协议，需要 Python 3.12、pysnmp 7.1.38、cryptography、openpyxl。testenc.py 需要支持伪终端的环境及 pexpect、cryptography。测试使用临时凭据，不需要生产设备口令。
