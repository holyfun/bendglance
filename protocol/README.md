# UnifiedState / BLE V0.1

ESP32-S3 是 Peripheral/GATT Server，K40 是 Central/GATT Client。使用 NUS 形式的服务：

| 项目 | UUID / 规则 |
|---|---|
| Service | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` |
| RX（手机写） | `6e400002-b5a3-f393-e0a9-e50e24dcca9e`，write-with-response |
| TX | `6e400003-b5a3-f393-e0a9-e50e24dcca9e`，notify 预留，MVP 不依赖它 |
| 帧 | 紧凑 UTF-8 JSON + 一个真实 LF 字节 `0x0A` |
| 分片 | 每片不大于协商 MTU - 3，按字节切片；中文可以跨片 |
| 上限 | JSON ≤4096 字节，最多 6 灯，道路名 ≤384 UTF-8 字节 |

每次发送完整快照；可合并未开始发送的更新，不中途替换正在发送的帧。下一帧在前一帧所有分片写回调成功后开始。写入失败或超时会断线再连，清除半帧。接收器超长帧丢弃到下一个 LF 后恢复。

```json
{"v":1,"session":"phone-service-uuid","seq":128,"ctx":"nav","nav":{"turn":"right","next":350,"road":"学府大道","spd":62,"lim":80,"remain":83000,"time":4320},"lights":[{"dir":"route","color":"red","sec":32,"ageMs":0}],"theme":"day","alerts":[]}
```

- `v` 当前为 1。`session` 每次 Android 服务重新启动或切换模式时改变；`seq` 为 0..4294967295 的递增整数。相同 session 中重复或倒序 seq 忽略。断线清空序列门限。序列溢出前生成新 session。
- `ctx`: `idle` / `nav` / `cruise`。`nav` 为完整对象或 null。`turn`: `unknown` / `left` / `right` / `straight` / `uturn` / `slight_left` / `slight_right` / `arrive`，V0.3 经用户授权增加 `sharp_left` / `sharp_right` / `keep_left` / `keep_right` / `roundabout`。通用环岛不含出口序号或环行方向。
- `next` / `remain` 单位米，`time` 单位秒，`spd` / `lim` 单位 km/h。未知数值为 null；未知道路名为 null。`ETA_TEXT` 是到达时刻，不作为剩余秒数。
- 灯 `dir`: `route` / `left` / `straight` / `right` / `uturn` / `unknown`。`color`: `red` / `yellow` / `green` / `unknown`。
- `sec` 为快照创建时校正后的剩余整数秒（0..3600），未知为 null。显式 0 和 null 不同。倒计时超过已知值后显示 `--`，不自行推断下一种灯色。
- `ageMs` 每个灯必填：最近一次有效高德灯事件到快照创建时的单调时间差。保活、导航更新、主题更新都不能重置它。接收后 `ageMs + 本地经过时间` ≥3000 为 stale，≥5000 灯失效。`sec` 已包含快照发送前的整秒校正，固件只减接收后的时间，禁止再次减 ageMs。
- `theme`: `day` / `night`。`alerts` 当前固定空数组，ALERT 预留。

每秒保活、字段更新时发送、BLE 就绪立即发送。Android 在真正开始传输一帧时生成快照，避免排队延迟冻结年龄。ageMs 不包含空中传输与各分片写回调耗时；MVP 存在至多一次传输的时间误差，路测需测量。不做跨设备时钟同步。

Android 6 秒无 10001（或开始导航状态事件）会发 idle；固件 6 秒无完整新快照回 IDLE。BOOT → IDLE → NAV；有新鲜相关灯时 LIGHT/COMBO 覆盖；灯消失/失效后回 NAV。未知秒数配已知灯色仍可 LIGHT 并显示 `--`。cruise 无灯暂显示 IDLE，多灯显示 LIGHT。

V0.4 Android以200m为可调“下一动作临近”阈值，**不把nextDistance当灯距**。远处已知动作配直行灯→LIGHT；近处匹配方向→LIGHT；V0.4.1近处非直行动作配不匹配灯→NAV（不再凭这种不确定关系资格进入COMBO）。unknown/无有效灯/灯源满3s不输出active灯，巡航本轮不推灯。COMBO只用既有nav+lights，不增加display-policy字段，最多6灯仍保留。

V0.4.1在Android抑制临近转向的不匹配灯，现有V0.4正式固件直接收到lights=[]并回NAV；只需更新0.1.4.1-policy-v041 APK。正式固件不必重复刷写。若从更早的V0.2升级，必须先刷支持5个V0.3新增turn的固件，否则旧parser拒收新turn整帧。JSON字段/v1/UUID/分片均未变。

样例均为构造数据：[scenarios.ndjson](fixtures/scenarios.ndjson)，不能作为实机字段证据。
