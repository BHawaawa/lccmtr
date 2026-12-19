# LCCMTR 调度网站

网站通过 LCCMTR 本机桥接读取地图和列车状态、执行调度。可由 Minecraft 专用服务器托管，也可独立启动。

## 随 Minecraft 服务端启动

安装 LCCMTR 和 Fabric API。LCCMTR 已内置 MTR 4.0.5，请移走独立 MTR。Linux x64 已内置 Node.js，未内置运行时的平台（含默认 Windows 开发包）需在 PATH 提供支持 `node:sqlite` 的 Node.js 24，或在 `site.properties` 的 `node` 项指定路径。网站日志为 `config/lccmtr-dispatch/site.log`。若沿用旧版 `config/lccuc-dispatch/`，以下操作均使用旧目录。

新配置为 `bind=127.0.0.1`、`direct=false`。在配置目录的 `bootstrap-password.txt` 写入至少 10 个字符的密码，重启专用服务器。账号库为空时将创建首个管理员（默认用户名 `user`），随后删除一次性密码文件。用浏览器访问 `http://127.0.0.1:14100`。已有账号时继续使用原数据库，不会重置密码。

旧配置可能仍然启用免登录模式。对外提供服务前请在 `site.properties` 中显式设置 `direct=false`，核对 `bind` 和 `origin`，重启生效。优先使用 HTTPS。桥接端口 `18766` 仅供本机通信。

### HTTPS 部署

如果端口映射为公网 `14188` → 内网 `14100`，且面板只做 TCP 转发，可以让网站直接提供 HTTPS。将域名指向映射公网 IP，准备对应域名的 PEM 格式证书链和私钥，放到配置目录中，然后写入以下配置（替换示例域名）。

```properties
bind=0.0.0.0
port=14100
origin=https://dispatch.example.com:14188
tlsCert=fullchain.pem
tlsKey=privkey.pem
```

浏览器打开 `https://dispatch.example.com:14188`。如果面板或反向代理负责 HTTPS，省略 `tlsCert` 和 `tlsKey`，保留与浏览器一致的 `origin`。跟网站同机的代理可访问默认回环监听。跨机器或容器的代理需要 `bind` 指向它可以访问的接口，并限制后端端口的访问范围。Minecraft 桥接端口 `18766` 固定在回环地址。

## 独立部署

需要继续独立运行网站时，在 `site.properties` 设置 `enabled=false`，保留原桥接环境变量 `LCCMTR_BRIDGE_TOKEN`，然后按下述方式启动独立网站。两种部署方式都使用同一格式的账号数据库。

## 在同一台 Windows 主机启动

1. 更新 Minecraft 服务端的LCCMTR JAR。在 PowerShell 中生成桥接密钥，并从同一终端启动 Minecraft 服务端脚本，让服务端继承环境变量。持久部署时可在两个服务各自的环境配置中保存同一密钥。

   ```powershell
   $env:LCCMTR_BRIDGE_TOKEN = node -p "require('node:crypto').randomBytes(32).toString('base64url')"
   ```

2. 在网站目录中创建第一个管理员。在同一 PowerShell 中继续，或为网站进程配置上一步的同一密钥。PowerShell 7 的 `-MaskInput` 会遮住密码输入。设定至少 10 个字符的密码。

   ```powershell
   $env:DISPATCH_BOOTSTRAP_PASSWORD = Read-Host '首个管理员密码' -MaskInput
   node server.mjs bootstrap user
   Remove-Item Env:DISPATCH_BOOTSTRAP_PASSWORD
   node server.mjs
   ```

3. 打开 `http://127.0.0.1:14100` 并用 `user` 登录。从地图或列车列表选中列车，选目标站台，点击「下发调度」。游戏内 OP 命令 `/lccmtr console` 可查看桥接是否启动。

独立启动时可设置 `DISPATCH_BIND=127.0.0.1` 限制为本机访问，Minecraft 桥接固定监听游戏主机的 `127.0.0.1:18766`。桥接密钥只配置在两个服务端。轮换密钥时同步更新两端并重启。

## 给其他玩家访问

在 HTTPS 反向代理中将调度专用域名的站点根路径转发到网站进程。启动网站前把 `DISPATCH_ORIGIN` 设为用户浏览器中的精确源地址，例如 `https://dispatch.example.com`。代理与网站同机时保留回环监听。

网站与 Minecraft 分开部署时，可从网站主机经 SSH 转发游戏桥接端口。用部署账号替换命令中的 `operator@minecraft-host`，并保持转发运行。

```sh
ssh -NT -o ExitOnForwardFailure=yes -L 127.0.0.1:28766:127.0.0.1:18766 operator@minecraft-host
```

为网站进程设置 `DISPATCH_BRIDGE_URL=http://127.0.0.1:28766/lccmtr/`。公开的反向代理入口只需指向网站。

| 环境变量 | 默认值及用途 |
| --- | --- |
| `LCCMTR_BRIDGE_TOKEN` | 网站和 Minecraft 共用的桥接密钥。 |
| `DISPATCH_DIRECT` | 独立启动默认 `false`。`true` 表示免登录，请勿对外开放。 |
| `DISPATCH_BIND` | 独立启动默认 `0.0.0.0`，新建托管配置为 `127.0.0.1`。 |
| `DISPATCH_PORT` | `14100`。网站监听端口。 |
| `DISPATCH_BRIDGE_URL` | `http://127.0.0.1:18766/lccmtr/`。网站后端连接游戏桥接的地址。 |
| `DISPATCH_DATA_DIR` | `server.mjs` 旁的 `data` 目录，保存 `accounts.sqlite`。建议纳入备份。 |
| `DISPATCH_BOOTSTRAP_PASSWORD` | 仅创建首个管理员时使用。 |

## 管理账号

- **只读账号**可查看轨道、站台和实时列车，能修改自己的密码。
- **管理员**可在线下发调度、调整站序和电梯设置。在「账号管理」中可新增、停用、删除账号、分配角色和重置密码。账号管理时至少保留一个启用的管理员。
- 网站账号独立于 Minecraft 玩家名和 OP 权限。会话最长 8 小时，网站重启后需重新登录。密码、权限或启用状态变更后，该账号的旧会话会失效。

运行后端回归测试可在源码目录执行 `node --test server.test.mjs`。

## 调度与编辑

- 选择列车后，可选择站台，也可点击「地图派车」，靠近轨道自动吸附，预览车长覆盖的区间后点击确认。扣车与紧急停车分别用于保持停车和快速制动，恢复或解除扣车后继续当前计划。轨道必须从列车当前行进方向可达。
- 线路选择器中的「新建线路」用于新建，也可以选择现有线路并编辑名称、增删和调整停站。保存后重新生成相关车厂路径。停站规则使用已保存线路与站台，可恢复继承值。
- 电梯设置可作用于全服默认值或指定轿厢。选择单台电梯后可调整其尺寸、偏移、旋转和开门面。
- 列车推送使用 `/api/trains/stream`。如代理开启响应缓冲，将此路径加入代理的缓冲例外。
- 「按车次运行」的列车出库后，地图和列表会显示当前车次，可以按车次号搜索。选中列车后展开逐站时刻表，可查看全程各站的计划到发时间和站台。共站换号时同一行显示到达车次和出发车次，返程再次停靠则另列一行。时间使用车厂运营时区，`+1` 表示计划出库日的次日。
- 逐站计划按计划出库时刻和该车底的 MTR 运行路径、加减速及停站时间计算。网页按列车当前进度与计划比较，偏差在 ±30 秒内计为正点；排队晚发不会重置计划，驶离终点站回库后不再计算偏差。
- 网页顶部的「运行图」可按线路、起终点站和时间范围查看区间运行图，也可以拖动横向查看。在途列车有对应的车次计划时，按计划到发时间绘制运行线并标明车次；没有对应计划时显示按默认间隔绘制的示意图。
