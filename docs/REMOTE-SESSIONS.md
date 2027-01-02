# 手机、桌面和终端接续同一段对话

在放有模型配置和代码的电脑上运行一个 `autodev3 server`。同一台电脑、另一台电脑和手机都可以打开它提供的网页。另一台电脑也能使用 CLI。每个设备都能看到同一会话的历史、提交问题、核对并批准或拒绝请求。关闭页面、退出终端或让手机休眠，已经受理的任务仍由服务端执行。

这是一套个人服务。所有配对设备共享同一身份和全部托管会话，任何设备都可以批准自己提交的请求。只给自己的受信设备配对。需要多人权限隔离时请使用独立的身份系统。普通 CLI、ACP 和实验服务的会话不会自动导入。

## 1. 在服务端启动

在仓库根目录用 JDK 21 构建一次。已拿到完整发行目录时，可直接运行其中的 `bin/autodev3`。服务、静态网页和 SQLite 支持都包含在发行物内。

```sh
./gradlew :cli:installDist
export PATH="$PWD/cli/build/install/autodev3/bin:$PATH"
# 换成自己的模型名和地址。下面假设本机已启动 oMLX。
export AUTODEV3_MODEL='Qwen4-35B-A3B-oQ4e-mtp'
export AUTODEV3_BASE_URL='http://127.0.0.1:18001/v1'
autodev3 server --approval
```

看到 `http://127.0.0.1:18080` 后保持这个进程运行。模型配置也可用 `--env-file /absolute/path/to/model.env` 提供，详见[模型配置](usage.md)。若模型需要密钥，只在服务端配置。先确认模型能成功完成一次对话。

| 启动选项 | 行为 |
|---|---|
| 不传 `--workspace` | 只对话，模型没有文件工具。 |
| `--workspace /absolute/path/to/repo` | 允许 `read`、`ls`、`find`、`grep`，使用当前文件内容。模型可能收到源码。不要选择包含密钥的工作区。无写入、Shell、插件、项目提示和 MCP。 |
| `--approval` | 每条请求到达队首后等待审批，15 分钟有效。省略时自动执行。审批覆盖该条请求，不会增加工具权限。 |
| `--port 18080` | 只绑定 IPv4 回环。`--port 0` 使用系统分配的端口，以实际输出为准。 |
| `--state-dir 目录` | 默认 `~/.autodev3/remote`。选用独立的私有目录，POSIX 权限为 `700`。本机其他命令需要传相同的目录。服务数据与模型配置文件都要放在工作区外。 |

声明 `AUTODEV3_CONTEXT_WINDOW` 后，服务会按照 `AUTODEV3_RESERVE_TOKENS` 和 `AUTODEV3_KEEP_RECENT_TOKENS` 自动压缩长对话。摘要由同一个模型生成，会额外调用模型。网页与终端仍显示原始对话。未声明窗口时不自动压缩。

启动时固定模型、端点、压缩设置、工作区和审批设置。重启时沿用相同设置和目录，或为另一组配置使用新目录。一个目录同时只能运行一个服务。SQLite 中可能有对话、工具参数和文件内容，请保护整个目录及其备份。

## 2. 为每个浏览器或远端终端配对

在服务端新开终端。若尚未加入 `PATH`，在同一仓库根目录执行下面的命令。

```sh
export PATH="$PWD/cli/build/install/autodev3/bin:$PATH"
autodev3 server pair
```

在下表所述的浏览器首页输入一次性配对码，点击“连接到服务”。配对码有效期 2 分钟，只能兑换一次。连续 5 次输入错误或生成新码都会使旧码失效。依次为每个设备生成新码。不要把配对码放入网址、脚本参数、日志或聊天记录。无需向手机传输模型密钥或复制服务端文件。

| 从哪里打开 | 地址或做法 |
|---|---|
| 服务端的桌面浏览器 | 打开 [本机首页](http://127.0.0.1:18080/)。 |
| 另一台电脑 | 在另一台电脑运行下面的 SSH 命令，保持终端打开，然后访问 [转发后的首页](http://127.0.0.1:28080/)。 |
| Android USB | 连接已授权调试的手机，执行下方 ADB 转发，在手机浏览器访问 [手机回环地址](http://127.0.0.1:18080/)。 |
| iPhone 或 Android 无线访问 | 使用手机端 SSH 客户端建立相同的本地端口转发，或打开自己受信任的私网 HTTPS 反向代理地址。手机上的 `127.0.0.1` 只有在手机已建立转发时才会到达电脑。 |

### 另一台电脑或手机的 SSH 转发

用自己的 SSH 用户名和主机名替换 `user@server`。手机 SSH 客户端里将本地监听设为 `127.0.0.1:28080`，远程目标设为 `127.0.0.1:18080`。手机系统可能暂停后台 SSH，使用时需保持隧道在线。

```sh
ssh -NT -o ExitOnForwardFailure=yes -L 127.0.0.1:28080:127.0.0.1:18080 user@server
```

网页会话列表会标出等待审批的会话。手机左上角的菜单出现圆点时，表示其他会话有请求等待处理。

若已有私网反向代理，在服务端使用独立域名，将整个站点代理到 `http://127.0.0.1:18080`，保留 `Authorization` 和 `If-None-Match`，关闭缓存及请求体、认证头日志。手机须信任站点证书。只允许受信网络访问，避免将服务直接发布到公网。已有 Caddy 和私网 DNS 时，可在现有配置中使用这样的站点块，替换域名并按部署环境取得证书。

```caddyfile
agent.example.com {
    reverse_proxy 127.0.0.1:18080
}
```

在 Safari 的分享菜单或 Android 浏览器菜单中选择“添加到主屏幕”。桌面浏览器也可创建快捷方式。首次从独立窗口打开可能需要重新配对。网页需要在线访问服务，不提供离线推理或后台通知。

### Android USB 转发

```sh
adb devices -l
# 替换为已授权设备的序列号
adb -s SERIAL reverse tcp:18080 tcp:18080
```

在手机浏览器打开 [AutoDev](http://127.0.0.1:18080/)，输入配对码后保持 USB 连接。使用结束后，再单独删除这条转发。

```sh
adb -s SERIAL reverse --remove tcp:18080
```

### 使用另一台电脑的终端

在另一台电脑安装 JDK 17+ 和完整的 CLI 发行目录。Linux 终端请使用 UTF-8 语言环境，未设置语言环境变量时启动器会使用 `C.UTF-8`。SSH 隧道建立后，在那台电脑上运行以下命令并按提示输入新配对码。模型配置只由服务端读取。

```sh
autodev3 pair --server http://127.0.0.1:28080
autodev3 sessions
autodev3 attach main
```

受信 HTTPS 根地址也可传给 `--server`。客户端不跟随重定向。要从同一台电脑连接不同服务，每个连接都使用独立的 `--state-dir`。本机服务终端可直接用启动目录运行 `sessions` 和 `attach`。

## 3. 用一条消息验证交接

1. 在服务端第二个终端运行下面两行。每次验证都生成新的请求编号。命令在请求入队后退出。

   ```sh
   request_id="check-$(uuidgen)"
   autodev3 attach main --send '记住交接编号 WX-7429，只回复编号。' --request-id "$request_id"
   ```

2. 在手机打开 `main`。如果启用了 `--approval`，请核对原文和到期时间再点“批准执行”。在刚才的终端运行 `autodev3 attach main --status "$request_id" --json` 查看回答。
3. 换到桌面网页，发送“刚才的交接编号是多少？”。在手机批准，检查两个页面是否都显示同一回答。桌面按 Enter 发送，Shift + Enter 换行。手机点箭头发送。
4. 在终端运行 `autodev3 attach main` 持续查看和输入。用 `/approve 请求编号` 或 `/deny 请求编号` 处理队首，输入 `/quit` 离开。其他设备仍可继续。

`autodev3 sessions --create review` 可新建会话，网页也有“新建会话”入口。会话名称长 1 到 64 个字符，请求编号长 1 到 128 个字符。两者首尾须为英文字母或数字，中间还可用点号、短横线或下划线。相同名称打开已有会话。`autodev3 attach review --once --json` 只获取一次快照，包含用户与助手的文本、当前请求和后续排队数量。脚本也可用 `--approve "$request_id"`、`--deny "$request_id"` 和 `--status "$request_id"`。

## 4. 断线、退出和恢复

- 网页和交互终端按修订号获取已提交的对话，内容未变时服务器返回 304。手机回到前台会立即刷新。界面显示已提交的消息，暂不逐字输出模型流。切换会话会在当前页面内保留各自草稿，刷新页面会丢弃未提交草稿。
- 同一会话按入队顺序执行。网页若提示提交未确认，保留原文直接重试即可复用请求编号。脚本应保存 `--request-id`，同一编号与原文重发只取回原请求。用相同编号发送不同文本会返回 409。审批冲突时刷新并核对当前队首。
- 设备有效期为 12 小时。浏览器凭据仅保存在当前标签页的 `sessionStorage` 中。退出请用菜单里的“退出此设备”，远端终端运行 `autodev3 logout`。终端收到撤销确认后才会删除本地凭据，断网时请恢复连接后重试。关闭标签页不会主动撤销服务端凭据。服务重启后所有旧设备均需重新配对，已提交的历史、队列和原审批截止时间保留。
- `DENIED` 和 `TIMED_OUT` 会推进队列。`FAILED` 和 `UNKNOWN` 会暂停当前会话。请先检查模型服务、原请求及回执，需要继续其他工作时新建会话。恢复期间可能重新请求模型并产生费用，详见[恢复协议](CLOUD-RUNTIME.md#恢复协议)。

## 接入其他客户端

网页静态资源由 JVM Gateway 提供。原生 Desktop、Android 和 iOS 客户端也可以直接复用相同 HTTP 协议。模型、工具和持久化始终留在服务端。原生应用应把设备凭据存入操作系统的安全存储，返回前台时重新获取当前会话，并在退出时撤销授权。

| 接口 | 用途 |
|---|---|
| `POST /v1/pair/code` | 仅服务端本机凭据可生成新配对码。 |
| `POST /v1/pair` | 发送 `{"code":"一次性配对码"}`，返回设备 `token`。后续请求使用 `Authorization: Bearer <token>`。 |
| `GET /v1/sessions` | 返回模型名、是否开启只读工具和审批，以及当前身份下的会话与修订号。 |
| `POST /v1/sessions` | 只接受 `{"id":"review"}`。权限及模型配置由服务端决定。 |
| `GET /v1/sessions/{id}` | 返回 `messages`、`current` 和 `queued`。保存响应的 `ETag`，下次在同一会话发送 `If-None-Match`。仅当 `current.status` 为 `WAITING` 时可审批 `current.requestId`，原文在 `current.text`。 |
| `POST /v1/logout` | 撤销当前设备。 |

提交、状态查询、审批及 SSE 订阅见[网关协议](CLOUD-RUNTIME.md#客户端协议)。每次提交最多 32,000 个 UTF-16 代码单元。网页展示文本，完整 SSE 日志可能包含工具结果。所有配对设备均有读取这些内容的权限。

## 复验

`./gradlew :cli:installDist :cli:test :gateway:test` 后运行 `node --test conformance/remote-sessions.test.mjs`。它使用本地模拟模型、隔离的临时数据库和独立命令行进程，覆盖配对、重启、审批、幂等、只读工具和退出。

真实浏览器脚本需另装 Playwright、Chromium 和 WebKit。使用新的私有目录，仅在专用测试工作区创建 `README.md`，内容为一行 `indigo voyage 7284`。配置好支持工具调用的测试模型后，按下面的顺序操作。脚本会执行三次对话，使用原始内容核对结果，并将测试截图保存在本地。

```sh
work=$(mktemp -d)
mkdir "$work/fixture"
printf '%s\n' 'indigo voyage 7284' > "$work/fixture/README.md"
npm install --prefix "$work/browser" playwright@1.61.1
"$work/browser/node_modules/.bin/playwright" install chromium webkit
(
  set -e
  autodev3 server --state-dir "$work/server" --workspace "$work/fixture" --approval --port 0 > "$work/origin" &
  server_pid=$!
  trap 'kill "$server_pid" 2>/dev/null || true' EXIT
  for attempt in $(seq 1 100); do
    [ -s "$work/origin" ] && break
    kill -0 "$server_pid"
    sleep 0.2
  done
  test -s "$work/origin"
  node docs/test-scripts/remote-browser-smoke.mjs "$(head -n 1 "$work/origin")" "$work/server" "$work/screens" "$work/browser/node_modules/playwright"
)
```
