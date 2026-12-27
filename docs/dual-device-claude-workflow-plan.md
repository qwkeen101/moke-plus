# 手机（moke-plus）+ 电脑（nyaterm-plus）双端跑 Claude Code 完整设计方案

> [!IMPORTANT]
> 本方案只做架构与改造设计，**尚未修改任何代码**。所有改造点均已对照 [moke-plus](https://github.com/qwkeen101/moke-plus) 与 [nyaterm-plus](https://github.com/qwkeen101/nyaterm-plus) 现行源码核实，可直接作为后续分阶段实施蓝图。

---

## 1. 问题根因与设计目标

核心三个痛点，本质上是同一个架构问题：**Claude 进程生命周期、启动入口与状态可见性分散在「手机客户端 / 电脑客户端」各自本地，而不是统一收口到「远端宿主机」**。

| 痛点 | 根因定位（结合双端现有代码） | 设计目标 |
| :--- | :--- | :--- |
| **1. 一断线，Claude 就停** | Claude 跑在普通 SSH 登录壳里，锁屏/切网断连触发 `SIGHUP` 直接杀进程。 | 所有 Claude 进程一律托管在远端 `tmux` 内；手机和电脑永远只是「无状态视图」，断网/杀 App 不停任务。 |
| **2. 换设备会多开** | `moke-plus` 有 `SessionPersistence.TMUX`，但 `nyaterm-plus` 目前靠连接里的 `post_login` 自动命令；一旦两端任一侧在登录自动命令里裸跑 `claude` / `claude -c`，连上就必多开一份。 | **单一事实源 + 幂等附着**：两端绝不自动裸跑 `claude`，统一附着到同一个远端 `tmux` 会话；服务端脚本 + 两端客户端三层防重。 |
| **3. 看不到谁在干活** | 远端缺少统一 Agent 状态源；`moke-plus` 只拉取 `session_name/windows/clients`，`nyaterm-plus` 的顶部 Tab 与底部 `TmuxWindowStrip` 也只画名称，没有运行/等待/完成标识。 | 通过远端 Claude Code Hooks 写入统一的 `tmux` 状态元数据，双端同时在 **Session 级** 与 **Window 级** 实时呈现「干活中 / 等你回复 / 已完成」。 |

---

## 2. 总体架构

```mermaid
flowchart TB
    subgraph Remote["远端宿主机（唯一进程宿主 & 状态事实源）"]
        Script["幂等入口 cc-mux<br/>已有直接 attach / 防同目录多开"]
        Tmux["tmux Server<br/>window-size latest / 托管所有 Claude"]
        Hooks["Claude Code Hooks<br/>UserPromptSubmit / PreToolUse<br/>PermissionRequest / Notification / Stop"]
        Meta["tmux Pane 自定义选项<br/>@agent_tool / @agent_state<br/>@agent_summary / @agent_updated"]
        Script --> Tmux
        Tmux --> Hooks
        Hooks -->|写入状态 & 发 BEL/OSC| Meta
        Meta -.->|读取只读快照| Tmux
    end

    subgraph Mobile["手机端 moke-plus"]
        MNet["mosh / SSH + 后台保活"]
        MObs["TmuxRemote.observe<br/>拉取 SESSION + WINDOW + PANE_STATUS"]
        MUI["TmuxPanel（Session汇总 + 展开Window）<br/>HomeScreen SessionCard 状态徽标<br/>TerminalAlerts 后台系统通知"]
        MNet --> MObs --> MUI
    end

    subgraph Desktop["电脑端 nyaterm-plus"]
        DNet["SSH（tmux -CC 或普通模式）/ 侧通道"]
        DPick["连接 tmux 选择器 / 自动附着<br/>附着时自动抑制 post_login"]
        DUI["顶部 Tab 状态点 + Hover 多窗口清单<br/>底部 TmuxWindowStrip 每窗状态灯<br/>全局远端会话切换面板"]
        DNet --> DPick --> DUI
    end

    Tmux <--> MNet
    Tmux <--> DNet
```

---

## 3. 远端宿主机层设计（双端共用的统一协议）

远端只依赖 `tmux` 与 Claude Code 官方 Hooks，**不启任何常驻后台服务、不占端口、重启自动干净**。

### 3.1 `tmux` 基础配置（防断线 + 解决手机/电脑屏幕互相挤压）

在远端 `~/.tmux.conf` 中配置以下 4 项核心行为：

| 配置项 | 作用 |
| :--- | :--- |
| `set -g window-size latest` | **双端同连核心开关**（tmux 2.9+）：按最后操作/聚焦的客户端自动调整窗口尺寸，避免手机（~45 列）把电脑（~160 列）压变形。 |
| `setw -g aggressive-resize on` | 同一 session 下不同 window 可按各自观看端独立调整尺寸。 |
| `set -g allow-passthrough on` | 允许 tmux 内的 Claude Hook 发出 `OSC 9` / `OSC 777` 通知透传到外层终端（供 `moke-plus` / `nyaterm-plus` 捕获）。 |
| `set -g monitor-bell on` | 后台窗口触发 `BEL` 时置位 `window_bell_flag`，既可作为无 Hook 兜底，也能在双端窗口条上立刻标亮。 |

> [!TIP]
> 手机和电脑同时挂在同一个 tmux session 时，日常靠 `window-size latest` 即可无感切换；如果某次就是想独占视野，两端均支持 `-D` 接管（`moke-plus` 已有「接管」动作，`nyaterm-plus` 接入时提供 `-D` 选项），只踢掉另一端视图，远端 Claude 不受任何影响。

### 3.2 幂等入口与防多开脚本：`~/.local/bin/cc-mux`

无论从手机还是电脑调用，遵循**绝不裸跑 `claude`** 的原则，同时支持两种组织方式：

1. **多独立 Session 模式（一个项目/任务一个 session）**：
   * `cc-mux open <session_name> [project_dir] [--cc] [--detach]`
   * 逻辑：
     1. 若 `=<session_name>` 已存在 → 直接 `tmux [-CC] attach-session [-D] -t =<session_name>`，**不启动任何新进程**。
     2. 若不存在 → 扫描当前 tmux server 下所有 pane（`list-panes -a`），检查是否有其他会话已在同一规范化 `realpath <project_dir>` 目录运行着 `claude`：
        * 发现已有 → 打印提示（如 `已有会话 cc-moke (window 1) 正在此目录运行 Claude`），默认直接附着过去（或加 `--force` 才允许新开），彻底消灭「同目录双开撞代码」。
        * 无冲突 → 创建新 session、切入目录、启动 `claude`，再附着。
2. **单主 Session 多 Window 模式（一个总 session 下开多个 window）**：
   * `cc-mux win <session_name> <window_name> [project_dir] [--cc] [--detach]`
   * 逻辑：若 `<session_name>:<window_name>` 已存在则直接 `select-window` + 附着；不存在则做同样的目录防重检查后在该 session 下 `new-window -n <window_name>` 并启动 `claude`。

### 3.3 统一 Agent 状态协议（Pane → Window → Session 三级汇总）

#### 状态定义与优先级

| `@agent_state` | 语义 | 汇总优先级 | 视觉规范（双端统一） |
| :--- | :--- | :---: | :--- |
| `waiting` | 等你回复 / 等权限审批 / 等交互选择 | **1（最高）** | 橙/琥珀色圆点或胶囊 + 触发提醒 |
| `working` | 正在思考 / 读写文件 / 执行命令 | **2** | 绿色运行点或胶囊 |
| `done` | 本轮已做完，等待你审阅或下达下一步 | **3** | 蓝色圆点 / 已完成胶囊（切入查看后本地消未读） |
| `idle` / 空 | 空闲或普通 shell | **4** | 不显示状态徽标 |

#### 写入字段（tmux pane 级 user options）

所有字段写入 Claude 所在的具体 pane（`tmux set-option -p -t "$TMUX_PANE" ...`），即使切到别的窗口也绝不写串：

* `@agent_tool`：工具标识（如 `claude`，后续可平滑扩展 `codex` / `gemini`）
* `@agent_state`：`working` | `waiting` | `done` | `idle`
* `@agent_summary`：简短人类可读摘要（≤ 64 字符、清洗控制符，例如 `Edit TmuxPanel.kt`、`等待确认: Bash`、`已完成`）
* `@agent_updated`：Unix epoch 秒时间戳（用于「N 分钟前」与客户端已读水位比对）

#### Claude Code Hooks 事件映射（`~/.claude/settings.json` → `~/.local/bin/cc-hook-status`）

| Claude Code Hook 事件 | 写入 `@agent_state` | 写入 `@agent_summary` | 终端 / 离线提醒动作 |
| :--- | :--- | :--- | :--- |
| `SessionStart` | `idle` | `就绪` | 无 |
| `UserPromptSubmit` | `working` | `思考中…` | 无 |
| `PreToolUse` | `working` | `<tool_name>` + 简短参数（如文件名/命令前缀） | 无 |
| `PermissionRequest` | `waiting` | `等待确认: <tool_name>` | 发 `BEL` + `OSC 9/777`（可选 Webhook 离线推送） |
| `Notification`（等待输入/权限类） | `waiting` | 截取通知摘要 | 发 `BEL` + `OSC 9/777`（可选 Webhook 离线推送） |
| `Stop` | `done` | `已完成` | 发 `BEL` + `OSC 9/777`（可选 Webhook 离线推送） |
| `SessionEnd` | 清除全部 `@agent_*` | — | 无 |

#### 脏状态防护与无 Hook 降级

1. **防「假干活中」**：若 Claude 异常崩溃或被 `kill -9` 没走到 `SessionEnd`，两端在解析时检查该 pane 的 `#{pane_current_command}`——只要前台已经退回普通 shell（`bash` / `zsh` / `fish` / `sh` 等），直接把残留的 `working` / `waiting` 视为 `idle`。
2. **多窗口 / 多分屏向上汇总规则**：
   * **Window 状态** = 该 window 内所有 pane 状态的最高优先级；
   * **Session 状态** = 该 session 内所有 window 状态的最高优先级 + 各状态计数（例如：`1 等回复 · 2 干活 · 1 完成`）。
3. **无 Hook 服务器优雅降级**：若远端未配置 Hooks，客户端仍根据 `#{window_bell_flag}` 和本地收到的 `BEL` / `OSC 9/777` 标记「有提醒」，不依赖 Hooks 也能看到基本状态。

---

## 4. 手机端 `moke-plus` 改造设计

### 4.1 现状复用（无需重造轮子）

* `SessionPersistence.TMUX`（[Host.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/data/Host.kt#L21)）连接时先选远端 tmux 会话，附着时自动跳过 `loginCommand`（[SshTransport.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/SshTransport.kt#L157-L160)、[MoshTransport.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/MoshTransport.kt#L255)），且已打开同一远端会话时直接复用本地标签（[TmuxLaunchPolicy.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/TmuxLaunchPolicy.kt#L26-L44)）。
* `TerminalAlerts`（[TerminalAlerts.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/TerminalAlerts.kt#L23-L141)）已支持后台 `BEL` / `OSC 9` / `OSC 777` 系统通知并点击直达会话。
* 「会话」页已每 5 秒轮询受管 tmux 会话（[HomeScreen.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/ui/HomeScreen.kt#L241-L251)）。

### 4.2 代码改造点

#### A. 远端探针与 Rust 核心解析扩展
* **[TmuxRemote.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/TmuxRemote.kt#L315-L335)**：
  * 在 `observe()` 里保持既有 `SERVER / SESSION / CLIENT_PANE` 严校验不变，追加只读 `list-windows -a` 与 `list-panes -a` 输出两类新记录：
    * `WINDOW|<session_id>|<window_id>|<window_index>|<window_active>|<window_bell_flag>|<escaped window_name>`
    * `PANE_STATUS|<session_id>|<window_id>|<pane_id>|<pane_active>|<escaped pane_current_command>|<@agent_tool>|<@agent_state>|<@agent_updated>|<escaped @agent_summary>`
  * 复用现有 `paneField()`（`%` / `|` 转义）与长度/控制符守卫；可选字段异常只丢弃该状态样本，绝不破坏会话身份验证。
  * 新增受 `moke_verify` + `condition(target)` 保护的 `selectWindow(target: TmuxSessionRef, windowId: String)` 与带目标 window 的 `open(..., windowId: String? = null)`，支持从面板一键跳到指定 window。
* **[tmux_wire.rs](https://github.com/qwkeen101/moke-plus/blob/main/core/crates/moke-domain/src/tmux_wire.rs#L335-L470) & `moke-ffi`**：
  * 扩展解析 `WINDOW` 与 `PANE_STATUS`，在 `moke-domain` 内实现纯函数聚合（Pane → Window → Session 汇总、shell 退回防僵尸判定），通过 UniFFI 暴露给 Kotlin 层。

#### B. 会话未读状态管理
* **[SessionManager.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/terminal/SessionManager.kt)**：
  * 在 `TermSession` 上增加：
    * `unreadAlert: StateFlow<SessionAlertBadge?>`（后台收到 `BEL` / `OSC 9/777` 时置位，点进会话清零）；
    * `seenAgentWatermark: Map<String, Long>`（记录本地看过的 `pane_id -> @agent_updated`，用于切进会话后消除 `done` 蓝色未读高亮）。

#### C. UI 展示（遵循 Moke 现有克制水墨视觉）
* **tmux 面板 & 选择器（[TmuxPanel.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/ui/TmuxPanel.kt#L380-L460)）**：
  * 每个 Session 行展示：**会话名 + 窗口/客户端数 + Session 级汇总状态胶囊**（如 `等你回复` / `2 干活中` / `已完成`）。
  * Session 行下方支持展开 **Window 子行**（若包含 `waiting` 或 `working` 窗口，可默认展示紧凑摘要或一键展开），每行显示 `index: window_name` + 状态点 + `@agent_summary`；点击某 window 直接切换过去（当前 session 走 `select-window`，其他 session 走 attach + `select-window`）。
* **会话列表卡片（[HomeScreen.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/ui/HomeScreen.kt#L984-L1026)）**：
  * `SessionCard` 展示该会话的最高优先级状态徽标（或聚合计数）及摘要行（如 `1: ui-fix · 等待确认: Bash`）；
  * 底部导航「会话」Tab 图标在存在 `waiting` 或未读提醒时亮状态点。
* **终端顶栏（`TerminalScreen.kt`）**：
  * 当当前所在 tmux session 里有**其他非当前窗口**变为 `waiting` 时，在顶栏 tmux 入口图标上亮一个小圆点提醒切窗。
* **防误配置提示（[HostEditScreen.kt](https://github.com/qwkeen101/moke-plus/blob/main/app/src/main/java/com/briqt/moke/ui/HostEditScreen.kt#L510-L560)）**：
  * 当「会话持久化 = tmux」且 `loginCommand` 非空时给出明确提示，说明附着 tmux 会跳过 `loginCommand`，避免误把启动命令配错位置。

---

## 5. 电脑端 `nyaterm-plus` 改造设计

### 5.1 现状盘点

* 已有 `tmux -CC` 控制模式（[tmux/README.md](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-transport/src/tmux/README.md#L1-L8)）及每 2 秒轮询 `list-windows`（[tmux/session.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-transport/src/tmux/session.rs#L63-L65)），底部有 `TmuxWindowStrip`（[tmux.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/tmux.rs#L604-L660)）。
* 已有针对 Claude Code 的轻量 shell Hook 示范（[claude_code.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-transport/src/ssh_shell_integration/claude_code.rs#L1-L40)，只做 OSC 7 目录上报，与 `~/.claude/settings.json` 兼容合并）。
* **两大缺口**：
  1. 连接 SSH 时没有「先看远端已有 tmux 会话再选/附着」的持久化模式，用户容易把 `claude` 写进 `post_login`（[ssh.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/session/session_runtime/start/config/ssh.rs#L122)）导致换设备多开；
  2. 顶部 Tab、底部 `TmuxWindowStrip`、侧边活动会话都没有显示运行/等待/完成状态，[bell.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/terminal/bell.rs#L1-L78) 也仅播放声音，不留视觉徽标。

### 5.2 代码改造点

#### A. 防多开：补齐 SSH 连接的 `tmux` 持久化接入与本地复用
* **数据模型与连接编辑器（`nyaterm-core` + `nyaterm-connections-gpui`）**：
  * 给 SSH 连接配置新增可选的 `tmux_persistence` 字段（默认 `None`，完全兼容旧配置和云同步）：
    * `None`：普通连接；
    * `Picker`：连上后经独立 SSH exec 通道探测远端 tmux 的 sessions + windows + `@agent_*` 状态，弹出 **Tmux 会话/窗口选择浮层**（可选普通模式或 `tmux -CC`、可选 `-D` 接管、可直接新建、也可进入普通 shell）；
    * `AutoAttach { session_name, control_mode, detach_others }`：连上自动幂等附着 `tmux [-CC] new-session -A [-D] -s <name>`。
  * 只要进入 `Picker` 或 `AutoAttach` 路径，**自动抑制 `post_login`**（[ssh_worker.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-transport/src/ssh_worker.rs#L624-L666)），从根源杜绝电脑端自动命令再起一份 Claude。
* **工作区本地复用防重**：
  * 打开目标主机的某个远端 tmux session 时，检查当前已打开的 Tab 中是否已有存活会话绑定同一 `(host_key, tmux_session_id)`；如有则直接聚焦该 Tab（或切到对应 window），不再重复建连接。

#### B. 状态采集（同时覆盖 `tmux -CC`、普通 tmux 与普通 SSH）
* **`tmux -CC` 路径（[tmux/session.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-transport/src/tmux/session.rs#L63-L65)）**：
  * 在现有 2 秒周期的 `list-windows` / `list-panes` 刷新中，补拉 `#{pane_current_command}`、`#{window_bell_flag}`、`#{@agent_tool}`、`#{@agent_state}`、`#{@agent_updated}`、`#{@agent_summary}`；
  * 在 `TmuxWindowInfo` 与 `TmuxStatePayload` 增加窗口级与会话级聚合状态，沿用现有 `SessionEvent::TmuxState` 推送，**零额外连接开销**。
* **普通 SSH / Mosh / ET 路径**：
  * 对处于 tmux 观测中的 SSH 会话，复用已有 SSH exec 侧通道（每 3~5 秒）查询一次 `list-sessions` + `list-panes -a`（与 `moke-plus` 使用同一套 `@agent_*` 字段约定）；
  * 在 [effects.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/terminal/terminal_runtime/buffer/effects.rs#L27-L30) 处理 `effects.bell`（并补充 `OSC 9` / `OSC 777` 通知解析）时，对非当前聚焦 Tab 记录未读提醒标记，切换聚焦时自动清除。

#### C. 桌面端 UI 展示（Session 级 + Window 级一眼看清）
* **底部 tmux 窗口栏 `TmuxWindowStrip`（[tmux.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/tmux.rs#L604-L660)）**：
  * 每个 `index: window.name` 标签前显示状态灯（🟠 `waiting` / 🟢 `working` / 🔵 `done`），支持悬停显示 `@agent_summary`；
  * 左侧 tmux 图标旁加一个**「远端全部 tmux 会话」快切弹层**：一键查看同一台主机上的所有 tmux session 及其展开的 windows 和状态（解决多 session 并发时跨 session 总览的问题）。
* **顶部会话 Tab 与 Hover 卡片（[tabs.rs](https://github.com/qwkeen101/nyaterm-plus/blob/main/crates/nyaterm-desktop/src/features/layout/workspace/surface/tabs.rs#L570-L650)）**：
  * Tab 标题左侧显示 **Session 级最高优先级状态点**（`waiting > working > done`）；
  * 利用已有的 `session_tab_hover_card` 悬停卡片，直接列出该 Tab 对应 tmux 会话内各个 window 的状态清单和摘要，不用点进去就能扫完所有窗口。
* **活动会话列表 / 命令面板**：
  * 在活动会话项旁同步显示状态标签与汇总计数，可快速定位正在等你回复的会话。

---

## 6. 建议分阶段实施顺序

| 阶段 | 范围 | 独立交付物与验收标准 |
| :--- | :--- | :--- |
| **Phase 0：远端基座** | 远端宿主机（不改两个 App 代码） | 提供 `~/.tmux.conf` 片段、`cc-mux` 防多开脚本、`cc-hook-status` + `~/.claude/settings.json` 模板与一键安装脚本。<br>**验收**：手机锁屏不停、电脑/手机接管同一会话不多开、tmux 状态栏与手机通知准确触发。 |
| **Phase 1：`moke-plus` 手机端** | `core/moke-domain`、`core/moke-ffi`、`app/` | 扩展探针与 Rust 解析聚合；升级 `TmuxPanel`（Session+Window 两级状态与一键切窗）、`SessionCard` 状态徽标与未读提醒；补全 Rust + JVM 单测。 |
| **Phase 2：`nyaterm-plus` 电脑端** | `nyaterm-core`、`nyaterm-transport`、`nyaterm-desktop`、`nyaterm-connections-gpui` | 补齐 SSH `tmux_persistence` 选择器/自动附着并抑制 `post_login`；扩展 `tmux -CC` 与侧通道状态采集；升级顶部 Tab、Hover 卡片、底部 `TmuxWindowStrip` 与全局会话快切弹层；补全单测。 |

---

## 7. 开始动手前待确认的 3 个细节

1. **电脑端 `nyaterm-plus` 连 tmux 的默认偏好**：更常用原生投影的 `tmux -CC` 控制模式，还是普通终端内嵌 `tmux`？（方案两者都兼容，决定选择器里的默认开关）。
2. **手机彻底断网 / App 被杀后台时的“离线推送”**：终端 BEL/OSC 只能在连接存活时触达；是否需要让远端 `cc-hook-status` 预留可选的 Webhook 推送口（如 Bark / ntfy / 飞书 / Telegram）？
3. **远端脚本部署方式**：只需要生成一份独立的一键安装脚本手动在服务器跑一次，还是后面也希望在 `moke-plus` / `nyaterm-plus` 里做个「一键安装/更新远端状态 Hook」入口？
