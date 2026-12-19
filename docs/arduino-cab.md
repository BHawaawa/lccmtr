# LCCMTR 实体驾驶台｜Arduino 开发交接

基线：仓库 `gradle.properties` 的 `mod_version=0.13.63`，Minecraft 1.20.1 Fabric，MTR 4.0.5。仅用于游戏模拟。§1–4 是现有实现；§5–6 是待开发方案，不是已经存在的 COM 接口。示例中的 `42` 只代表某一次收到的 `generation`。

## 1. 先确定边界

```text
现有：Android APP ── CabLink 加密 TCP ──► 电脑上的 MC 客户端 ── Fabric ──► 游戏服务端/MTR
首版：Arduino ◄── USB 串口 ──► 新写的电脑桥接程序 ◄── 同一 CabLink ──► 同一 MC 客户端
```

**建议让桥接程序代替手机，复用原版 `CabLink.java`。** 这样板子只扫描手柄、按键和驱动仪表；电脑处理配对、JSON、上下文和互锁。电脑端连接 `127.0.0.1:39051`，不是 Minecraft 服务器地址。无需改模组、模拟按键或连接调度网站。现有实现一次只服务一个连接，手机和桥接程序不能各连一次；若必须同时使用，需另做输入仲裁和显示共享。若要求无线直连，则板端还要完整实现 CabLink 互操作，不能直接发送明文。

### 源码导航（均相对仓库根目录，交接包保留这些路径）

| 路径 | 复用或查阅点 |
|---|---|
| `src/client/java/cn/lccmtr/client/phone/CabLink.java` | **直接复用**，仅依赖 JDK。客户端用 `new CabLink(socket, false)`，不要修改包名或另写加密算法。 |
| `phone/src/CabActivity.java` | `Bridge.command`、`Connection.run`：APP 排队、超时、配对与请求响应循环。Android 代码仅供参考。 |
| `phone/assets/cab.js` | `command`、`render`、`move`、`branches`、`planRoutes`：UI 到操作的映射。 |
| `src/client/java/cn/lccmtr/client/phone/{CabServer,CabCommands}.java` | 游戏客户端的监听、绑定、过期处理。不是桥接程序要启动的服务。 |
| `src/client/java/cn/lccmtr/client/mtr/{PhoneCab,MtrDriverHud}.java` | `Frame`、`Reading`、`update`、`release`：字段、锁定、代号、转发。 |
| `src/main/java/cn/lccmtr/mtr/{MtrCommands,MtrOperations}.java` | `validCabNotch`、`cabControl`：模拟器最终校验及实际执行。 |
| `phone/test/CabLinkTest.java` | 原仓库运行 `./dev.ps1 testCabLink`。只测链路，不代表真车游戏联调或硬件测试。 |

## 2. 电脑桥接程序怎么接入现有接口

1. 游戏进世界后才监听；`-Dlccmtr.phone.disable=true` 会关闭此功能。联机时服务端也要装同版 LCCMTR。持有效驾驶钥匙，进入有手动驾驶权限的车，退出菜单。仅能看到 HUD 不代表能驾驶。
2. 同机直接用回环地址。可选的局域网发现：UDP 39051 发送 UTF-8 `LCCMTR-CAB/1?`，空闲时回复 `LCCMTR-CAB/1 0.13.63`。只接受本地、链路本地或回环来源；不要做公网映射。
3. TCP 39051 先由 `CabLink` 完成握手。以下字符串均为 **`link.send()` 的参数**，不是线上明文，也不是以换行符分帧。`HELLO` 末尾自带空格，版本必须与实际安装版本完全一致；把版本做成配置。收到 `VERSION ...` 时提示不匹配并停止。
4. 收到 `PAIR` 后在电脑显示 `link.code`，保留前导零。玩家在 **45 秒内**于游戏聊天输入 `/lccmtr bind 该8位码`。显示配对码不能阻塞轮询；未绑定时仍需持续发送空字符串，收到 `{"waiting":true}` 继续等待。必须先收到正常 HUD 再发操作。`/lccmtr unbind`、离开世界或断线后重新配对，不保存旧码。

以下是**桥接主循环示意**，不是完整工程。`ui`、`inputs`、`parseHud`、`validateOrEmpty` 是要实现的函数或对象；串口读取、显示和看门狗不能阻塞网络线程。

```java
// import cn.lccmtr.client.phone.CabLink;  // 原版源码见上表
try (Socket socket = new Socket(Proxy.NO_PROXY)) {
    socket.connect(new InetSocketAddress("127.0.0.1", CabLink.PORT), 3000);
    CabLink link = new CabLink(socket, false);
    link.send(CabLink.HELLO + configuredModVersion);
    String reply = link.receive(80);
    if (!"PAIR".equals(reply)) throw new IOException(reply);
    ui.showPairCode(link.code);                  // 非阻塞显示，等待玩家手工确认
    Hud hud = null;
    while (running) {
        Event ev = inputs.poll(100, TimeUnit.MILLISECONDS);
        String cmd = validateOrEmpty(hud, ev);    // 无事件、waiting、过期、锁定或不匹配均返回 ""
        link.send(cmd);                          // 一发一收，空字符串也是加密帧
        hud = parseHud(link.receive(262144));    // waiting → null；正常帧记录本机单调接收时间
        updatePanelAndInvalidateOldEvents(hud);
    }
} finally {
    clearInputsAndLockPanel();                   // 不向新连接重放上次档位
}
```

- APP 最多排 8 个事件，入队新档位时删除待发旧档位；超过 450 ms 的输入改发空串。`CabServer` 队列也是 8，满时断开；游戏 tick 每次最多取 1 条未满 500 ms 的输入。不要在每次 `loop()` 发档位。
- 服务端每轮回复后休眠 35 ms。无操作时 `PhoneCab` 通常约 100 ms 发布一次，回复可能重复或仍是上一状态。APP 以本机距上次正常帧 **<1200 ms** 为新鲜；游戏端读数有效期 1500 ms。绑定后超过 1500 ms 未发布 HUD 会断开。另有 socket 读超时 2500 ms、会话失活检查 3500 ms，不要把它们当作允许继续控制的时间。
- `CabLink` 封装双方临时密钥交换、配对码、AES-GCM 及长度帧，不需要把密钥、绑定码或原始 JSON 发给单片机。不要把 TCP 连接当 HTTP、WebSocket 或串口。

## 3. 操作字典：桥接程序 → CabLink

格式 `generation:action:value[:text]`。无换行，动作区分大小写，`value` 必填，格式 `-?[0-9]{1,4}`，无参数用 `0`。代号使用**操作发生时**最新有效帧的十进制值。游戏端 `receive(128)` 限制的是整条明文 **UTF-8 字节数 ≤128**；不要只量字符串长度。目的地按 APP 做 `trim()`、半角冒号改全角 `：`，另有 120 个 Java 字符上限。超长直接提示，不截断改目的地。

| 实体动作 | 解密后示例 | APP 条件与实际语义 |
|---|---|---|
| 动力手柄 | `42:notch:5` | P1…P9 = 1…9；开门不可给正动力。绝对档，不是增量。 |
| 惰行 / 常用制动 / 紧急制动 | `42:notch:0` / `42:notch:-3` / `42:notch:-8` | N = 0，B1…B7 = −1…−7，EB = −8。共 **18 档**。冻结时不可用。 |
| 左、右门 | `42:open:1` / `42:open:2` | 行进方向左 1、右 2。停车、未冻结、门全关才开。 |
| 关门 | `42:close:1` / `42:close:2` | 停车、未冻结、已开门。按已开侧关闭；`side=0` 且门开时 APP 允许任一侧关。没有 `toggle`。 |
| ATO 接通 | `42:ato:0` | 按线路手动驾驶，已起步且门关。不是开关；成功执行任意 `notch`（包括 N）会取消 ATO。 |
| 调车 / 冻结 / 恢复 | `42:shunt:0` | 停车，依当前模式切换，受侧线配置限制。只发一次。 |
| 换向 | `42:reverse:0` | 手动调车、停车，仍需满足轨道条件。不是连续方向量。 |
| 恢复按线路驾驶 | `42:line:0` | 停车，手动调车或调车冻结。不是 ATO。 |
| 选分支 / 确认 | `42:select:0` / `42:confirm:0` | 手动调车，`options` **零基**下标。前者只改变本地选择，后者提交指定分支。快速确认用刚选的下标，不用旧 `selected`。 |
| 预排追加 / 目的地 | `42:plan-add:0` / `42:plan-destination:0:东站` | 手动调车、未提交。追加取 `routePlan.choices` 零基下标，不能拿主分支列表代替。 |
| 预排撤销 / 清空 / 确认 | `42:plan-undo:0` / `42:plan-clear:0` / `42:plan-confirm:0` | 手动调车。撤销、确认要求未提交且存在步骤；已有计划可清空。 |

**执行规则：** `lock` 必须为空，`reading` 存在且 `canControl=true`，数据新鲜，模式必须已识别。`调车冻结` 可能仍然 `lock=""`，只允许停车后 `shunt` / `line`。APP 用 `speed === 0` 判断停车，服务端另验 `isMoving`、驾驶者、列车和调度状态。不要从速度表四舍五入后的 0 推断停车。

**无逐条 ACK。** 档位成功通常不返回消息；检查后续 `reading.power`、`mode`、`doors` 等实际值，不能把请求直接显示成实况。`status` 为短暂反馈（约 2.4 秒），不是确认号。不要因回帧滞后自动重发。`release` 是游戏客户端内部操作，不在外设白名单。没有指定列车 ID、直接设定速度、鸣笛或切换信号灯的外设动作。

## 4. HUD：CabLink → 电脑桥接程序

完整模拟帧和判定用例见同目录 `arduino-cab-cases.json`。该文件是测试夹具，不是连续发送的网络报文。解析器应允许未知字段，`reading` 在无数据时可能**缺省**。缺关键控制字段时锁定，不要用默认值解锁。

| 字段 | 类型与意义 |
|---|---|
| `waiting` | `true` 表示等待；不更新正常 HUD 时间，不接收操作。 |
| `generation` | 上下文代号，不是帧号。换车、模式或锁定上下文变化、主分支目的地列表变化可能递增。变化时清除旧输入，不能给旧事件补新代号。 |
| `lock` / `status` / `error` / `info` | 控制锁定原因 / 短反馈 / 故障文本 / 面板提示文本。故障时熄灭通行灯并显示故障，不能因为有旧速度就允许操作。 |
| `reading.speed` / `meters` / `power` | km/h 浮点数 / 目标距离 m（负数显示未知）/ 实际档位整数。 |
| `reading.mode` / `canControl` | `手动驾驶`、`手动调车`、`调车冻结`、`ATO运行`；布尔驾驶资格。其他模式按不可控处理。 |
| `reading.routeName` / `currentStation` / `nextStation` / `target` / `secondaryTarget` | 线路、本站、下一站、运行目标、第二目标。可为空。 |
| `reading.timestamp` | MC 客户端 `System.nanoTime()`，不是 Unix 时间，不跨设备比较。 |
| `limit` | km/h，轨道限速缺失时 HUD 可能回退到仪表量程，不是精确的 ATP 许可速度。 |
| `doors` / `side` | 现有遥测为 0 关、100 开，判断 `>0` 即开；侧别 0 未指定、1 左、2 右。 |
| `aspect` / `stop` | 最近真实信号：0 绿、1 黄、2 红、−1 无信号。`stop` 是独立 STOP 提示灯，**不是已停车**。 |
| `preview[]` | `{distance,signal,label,limit,flags}`；距离 m，信号 0/1/2 同上，3 无信号。`flags` 按位：1 站台、2 道岔、4 停靠点。取首个信号为 0…2 的条目显示前方信号距离。 |
| `options[]` / `selected` | `{destination,angle,speed,remaining,signal}` / 零基下标。角度负左、零直、正右；速度 km/h，剩余 m。`destination` 作为不透明标识，别解析成站名。 |
| `routePlan` | `{destination,junction,steps,choices,committed}`。步骤含 `{junction,destination,angle,speed}`。选项结构同 `options`。预排变化不一定改变代号，提交前还要复核选项标识。 |

## 5. 建议新增：USB 串口协议 v1（两端都要写）

首版使用 USB 串口、115200、8N1、ASCII、每行 LF，接收兼容 CRLF。每行最多 96 字节含行尾，超长丢弃到换行。固定缓冲区、严格校验字段数和取值，不允许串口原文直接透传到 TCP。板型、引脚、ADC 量程和接线未指定，使用可配置映射，不假定 10 位 ADC 或固定电压。

```text
PC → 板：S,token,generation,enable,mode,speed10,limit,power,doors,side,aspect,stop
示例：   S,81,42,1,M,356,80,3,0,0,1,0
板 → PC：H,81,42,3              心跳 + 物理档位，仅同步，绝不执行
板 → PC：E,81,42,NOTCH,4        一次手柄变化 → 42:notch:4
板 → PC：E,81,42,EB,1           独立紧急制动按钮 → 42:notch:-8
板 → PC：E,81,42,LEFT,1         左门按下（此例 35.6 km/h，应拒绝）
板 → PC：E,81,42,ATO,1          接通 ATO 请求 → 42:ato:0
PC → 板：LOCK                   立即锁定、清空待发事件、禁用驾驶指示
```

- `token` 是**桥接层新增**的短时状态编号，不发给 MC。每 100 ms 发一条新 `S`，编号递增，新连接从新的随机起点开始。板子回显事件采集时的 `token` 和 `generation`。桥接只接受本连接签发且未满 450 ms、代号仍一致的编号；锁定、换代、串口重开时作废所有旧编号。执行前按最新 HUD 再校验，门状态已变化则丢弃，不能把旧开门请求反转为关门。
- `enable` 为基本可控标志，不表示所有按钮可用。`mode=M/S/F/A` 对应手动驾驶/手动调车/调车冻结/ATO运行。`speed10` 为 km/h × 10 取整，仅用于显示。`doors`、`stop` 在串口压成 0/1。未配对、缺帧、过期或故障时重复发 `LOCK`，不显示假零速或绿灯。配对码与详细故障信息由 PC 显示。
- 板端每 100 ms 发 `H`；锁定时可发 `H,0,0,档位` 仅表示存活。双方 500 ms 未收到对端有效心跳或状态即锁定。**USB 拔掉时桥接必须关闭 CabLink**，不能继续发空串假装外设在线。网络线程阻塞时使用独立看门狗关 socket。游戏失联只会尝试撤掉仍与上次指令相同的正动力，且不会退出 ATO 或解除制动；**不保证回 N，更不保证停车**。提示玩家用电脑接手。
- 按键枚举建议 `LEFT/RIGHT/ATO/SHUNT/REVERSE/LINE/EB`，只接受按下沿 `1`，松开不发。门按 §3 生成明确 `open` 或 `close`；发出后等门状态变更或失败提示，禁止长按连发。分支和预排需另加列表下发，首版不做。
- 手柄按实测中心值校准 18 档，先做迟滞、稳定判定和断线检测，**异常读数不能夹成 P9、N 或 EB**。变档只发一次，心跳不能兼作档位命令。示例为 Arduino 风格的事件编码片段，调用前应已完成去抖、状态新鲜度和接管判定：

```cpp
void emitNotch(uint32_t token, int32_t generation, int notch) {
  if (notch < -8 || notch > 9) return;
  Serial.print("E,"); Serial.print(token); Serial.print(',');
  Serial.print(generation); Serial.print(",NOTCH,"); Serial.println(notch);
}
```

### 实体接管策略（不同于触屏，建议两端共同实施）

1. 上电、重连、换车、解除锁定或换代时，清空队列，要求按键先松开。手柄先与游戏实际档位对齐，**对齐本身不发指令**，之后新变档才可发。正动力被门锁拒绝后也不能关门即补发。无法对齐时提示驾驶员在电脑上接管。
2. ATO 时禁止普通手柄自动跟随及自动重发。提供明确的手动接管动作，例如按住接管键再移动手柄，发送一次所选档位。不要在 ATO 时周期性发 N。桥接如实现此功能，应另约定 `TAKEOVER,档位` 事件，仅在明确操作时转 `notch`。
3. 独立 EB 在有效、非冻结的可控状态下优先于普通档位，不要求手柄先对齐。清除未发送的普通输入，禁止被后续抖动覆盖；松开不发 N，解除必须是新的明确操作。锁定或失联时 EB 也可能无效，必须显示不可控。

## 6. 可直接复制给下一位 Agent 的任务

> 请以本交接文档及随附源码为准，实现仅用于 Minecraft 的 Arduino 实体驾驶台。先确认板型、手柄类型与实测档位值、按钮与灯屏清单；未确定前把 I/O 抽象成可替换模块，先实现模拟输入和回放测试。交付 Arduino 固件、独立 Java 17 USB↔CabLink 桥接程序、串口与模组版本配置、接线及校准说明。直接复用 CabLink.java，不改现有模组，不跳过游戏内绑定。首版支持 18 档、独立 EB、左右门、ATO、速度/限速/档位/信号与锁定指示；再做调车、换向和进路。实现失联、重新接管与去抖逻辑，按下列验收顺序报告实测与未测项目。

**验收顺序**

1. 无游戏：用 `arduino-cab-cases.json` 逐例回放，`null` 表示不发操作，连接存在时仍可发送空轮询。遍历 −8…9，拒绝 −9/10；测试按键长按、异常 ADC、串口半包、粘包、超长行。
2. 原仓库：根目录 `./dev.ps1 testCabLink` 检查已有链路。新桥接另测配对超时、错误版本、首帧前丢弃输入、旧代号及断线不重放。
3. 游戏停车联调：先在测试世界只读对照 HUD，再试左右门、门开禁牵引和 N；低速测试动力、制动、独立 EB、ATO 接管。确认仪表显示实际回读，不是请求值。
4. 故障联调：测试打开菜单、收钥匙、换车、拔 USB、关闭桥接、冻结网络。验证锁灯、断链、重连手柄仍在 P9 不自行加力；由电脑驾驶员准备接手。勿将失联表现描述为自动停车。
