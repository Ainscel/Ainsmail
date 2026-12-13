# Ainsmail 开发日志

---
更新日期：2026-11-15
当前分支：`test`（重构后的页面骨架）

## 现在到哪一步

页面框架、账号接入、Task 2.1 首拉落库、Task 2.2 增量 / IDLE / 已读回写已做完。Task 0.1 列表时间分隔、Task 0.2 一周内的日期、Task 0.3 正文长按选择已做完。Task 3.1 正文落文件已做完。下一步是 3.2 阅读与单个 WebView。模型分类、手势与视觉还没开始。


## 已经有的

- 窄屏 / 宽屏同一套导航。宽屏用 `TwoPaneStrategy` + `SplitLayout`：邮件是「列表 | 正文」，设置是「栏目 | 栏目内容」。分界线可拖，比例默认 40%，范围 35%～60%。
- 左侧遮罩：头像列 + 板块列。按钮、点空白、返回键开关。列表和遮罩上的横滑已删掉，等手势那一节再整段做。
- 邮箱会话是纯归约：`MailboxIntent` → `reduce` → `MailboxSession` → 投影。
  - 根界面只读 `MailboxChrome`（范围、板块、账号、提示）
  - 列表只读 `MailboxList`（筛选、行）
  - 正文按导航里的 mailId 取 `MailDetailUi`，打开的信不写入会话
- 样例账号和邮件由 `MailApp` 注入 `MailboxViewModel`。没有 Repository，也没有第二份实现。
- 设置里能读写 DeepSeek / Google 客户端密钥（`SecretStore`）。通知、隐私栏目是空的。
- 列表行结构、类型胶囊、筛选对话框、多选菜单、删除 / 归档 / 打标签的内存逻辑都在。视觉和弹簧还是占位水平。
- 归约有单元测试。`MailboxReducerTest` 覆盖板块、标签、删除、归档、以及「已读后 chrome 不变」。

## 明确还没做

按需求文档往后推，大致是这些大块：

1. 增量、IDLE 和已读回写已在 2.2 完成
2. 列表时间分隔（0.1）已做完：投影里分桶，列表另画一条分隔
3. 正文清洗落本地文件（3.1）已做完。下一步是 Markdown 阅读与单个 WebView（3.2）。列表预览来自洗完的 Markdown，不再读内存 `Mail.body`
4. DeepSeek 分类和标签池衰减
5. 需求第 7 节手势：列表横滑开遮罩、长按多选、左右滑快捷操作。分隔线不接手势
6. 样式、动效、流光等高完成度视觉

不要提前做：只有一个实现的 Repository、自建聚合的空类型、第三种宽屏空右栏抽象、撤销超时后再同步服务器。

## 接着开发时先看什么

- 改邮箱规则：`ui/mailbox/`（`MailboxReducer`、`MailboxProjection`、`MailboxViewModel`）
- 改导航和根组合：`ui/nav/`
- 改分栏 / 遮罩 / 头像列：`ui/shell/`
- 改列表 / 正文 / 设置页：`ui/list/`、`ui/detail/`、`ui/settings/`
- 领域枚举和模型：`model/`
- 样例数据：`data/SampleMailbox.kt`
- 已登录账号和凭证：`security/AccountBook.kt`、`security/SecretStore.kt`、`security/ProviderCredentials.kt`

---
下一次更新在后面接续日志。

---

## 2026-11-15 20:47

按开发先后写了 `docs/tasks/DevelopTask.md`。第 0 项页面骨架已勾完。下一步从第 1 项账号接入开始。视觉、手势和收信都还没勾。

## 2026-11-15 23:55

第 1 项账号接入完成。

- 加密文件升到 schema 2。DeepSeek 和 Google 客户端仍在 `Secrets`。QQ 授权码和 Gmail 刷新令牌在同一份文件的 `accounts` 段，不进 `Secrets`，`toString` 不带原文。保存密钥时不会清掉账号。
- QQ / Foxmail 用邮箱和授权码添加。显示名默认是 `@` 前一段，可以从相册选头像。这一阶段不连 IMAP。
- Gmail 在客户端 ID 或密钥没保存时不能添加。登录用系统浏览器、PKCE 和 `127.0.0.1` 回环，范围含 openid、email、profile、`https://mail.google.com/`。只把刷新令牌落盘。
- 还没有真实账号时，头像列和列表继续用样例。写入第一个账号后改成已登录账号，样例信清掉。设置里可以改显示名、换头像、删除账号。
- 下一步是第 2 项收信与本地库。手势和视觉仍未做。

## 2026-11-16 01:55

为注册 Google OAuth 客户端写了 `docs/legal/隐私政策.md`。

- 按现有产品写：无自有服务器；凭证用系统密钥库加密留在本机；Gmail 范围为 `openid`、`email`、`profile`、`https://mail.google.com/`；只有填写 DeepSeek 密钥后才把单封轻量正文发出去。
- 单独写了 Google 用户数据的有限使用，供同意屏幕上的隐私政策链接使用。
- 联系邮箱仍是占位，公开前需要换成真实邮箱。任务清单没有对应项，未改 `DevelopTask.md`。

## 2026-11-16 02:30

Gmail 登录从桌面回环改成 Android 客户端 + Play 授权。

- 设置里以 Android 客户端 ID 为准；Web 客户端密钥改为可选，不再作为添加门槛。
- 登录用 `AuthorizationClient`，授权完成后回到应用，不再监听 `127.0.0.1`。
- 仍请求 offline access，用 server auth code 换刷新令牌；若公开客户端换令牌失败，可再填同项目 Web 客户端密钥。

## 2026-11-16 02:35

按上述实现修正了 `docs/prd/需求文档.md`（版本 0.3）。

- 「桌面应用 + 系统浏览器 + 本机回环 + 必填客户端密钥」改为「Android 客户端 + Play 授权回应用 + 必填客户端 ID，Web 密钥可选」。
- 补充包名、SHA-1、同意屏幕与验收、模块表里的对应表述。

## 2026-11-16 02:42

用根目录 `Ainsmail.jpg` 换上应用图标。

- 生成各密度 `ic_launcher` / `ic_launcher_round` / `ic_launcher_foreground`。
- API 26+ 走白色底的自适应图标；清单补上 `roundIcon`。

## 2026-11-16 03:05

登录（尤其 Gmail / Play 授权）补了可诊断错误日志。

- 统一标签 `AinsmailLogin`（`LoginLog`）。只记步骤与原因，不写客户端密钥、授权码、访问令牌、刷新令牌原文。
- `GoogleAndroidLogin`：缺 Gmail 范围、无 server auth code、换令牌 HTTP / OAuth 错误、缺刷新令牌、userinfo 失败、`ApiException` 状态码都会打日志。
- `AccountLoginViewModel` / `AccountBook`：未配置客户端、授权页取消、落盘失败等路径同样记录。
- 令牌响应用 `diagnoseTokenResponse` 只暴露 `error` / `error_description` 或字段有无；单测覆盖不泄密。

## 2026-11-16 03:35

按「仅 Android 客户端」合规要求重构 Gmail 登录，清掉桌面回环 / offline access 遗留。

- 根因：`requestOfflineAccess(Android 客户端 ID)` 不符合 Google 规定（该参数必须是 Web server client），手机上表现为 `ApiException 8 [28405]`。
- 授权请求只带四个范围，不再 offline access、不再换刷新令牌、不再传客户端 ID 给 Play。
- 加密 schema 升到 3：Gmail 存 `accessToken` + 过期时间；去掉 `refreshToken`、设置里的 Web 客户端密钥与相关换令牌代码。
- `AccountLoginViewModel` 去掉 `pendingClient` / `waitingForBrowser` 等回环时代命名；设置与隐私政策、需求文档同步。

## 2026-11-16 03:50

对 Task 1 账号模块做可维护性 / 可扩展性审阅，结论写入 `docs/issues/审阅记录.md`。

总评：不是屎山；凭证边界与 `AccountBook` SSOT 可保留。要在收信前收口的雏形包括：同步层凭证出口、Gmail 令牌过期判定、设置反向依赖 `ui.account`、登录对话框状态堆在 `MailApp`、双 `SecretStore`、头像选择器重复、`AvatarScroller` 体积。

本轮按审阅落地：`AccountError` / `readImage` 迁出 UI 包、登录步骤入 VM、共享 `SecretStore`、`ProviderCredentials` + `credentialsFor`、Gmail 过期判定、图片选择器与 `AvatarScroller` 抽取、合并 `ApiException` 映射。不建空 Repository。

## 2026-11-16 03:56

重写 `DevelopTask.md` 第 2 项「收信与本地库」。

- 原 Task 2 把首拉、增量、IDLE、已读回写、归档不变量平铺成一条，验收边界不清，且把分类 / 标签写成了本阶段交付。
- 改为 **2.1 连通、落库与首拉**（IMAP 连通、板块映射、本地库信头与游标、7 天 / 30 天·50 封首拉、列表改订库 Flow）与 **2.2 增量、保活与本机状态**（UID 增量、IDLE / 15 分钟、当前范围刷新、已读回写、归档本机标记、不抢滑动主线程）。
- 正文清洗仍归第 3 项，模型分类仍归第 4 项；本项只预留类型 / 标签字段。仍强调有真实来源再落库、不建空 Repository。

## 2026-11-16 04:30

完成 Task 2.1：连通、落库与首拉。

- 依赖：Room 2.8.4 + KSP 2.3.4（适配 AGP 9 built-in Kotlin）、Angus Mail（Jakarta IMAP / XOAUTH2）。
- `MailDatabase` / `MailDao`：信头、本机已读与归档、同步游标；upsert 保留本地标记；类型 / 标签字段预留。
- `openImapStore`：QQ 授权码、Gmail XOAUTH2；令牌过期或鉴权失败 → `NeedsReauth`。`AccountBook.updateGmailAccess` 供重登写回。前台静默 `authorize()` 未接 Activity 回调，失败时 Snackbar 提示重登。
- `resolveRemoteFolders`：INBOX + SPECIAL-USE / 常见中英文名；对不上不归错夹。
- `MailFirstSync`：先 7 天，再按全局 50 封 / 30 天补历史；失败不清库。
- `MailboxViewModel`：真账号后订 `MailLocalStore.observeMails()`，触发首拉；本机意图仍走归约并 `persistLocalMails`。
- 单测：`FirstSyncPolicyTest`、`ReplaceMails` 归约。本机工程路径含「项目」，Windows 上 Gradle 测试进程 ClassNotFound（args 文件编码），`:app:compileDebugKotlin` 已通过；ASCII 路径下再跑测试。
- 下一步：Task 2.2 增量 / IDLE / 已读回写。

## 2026-11-16 06:10

审阅并修好 Task 2.1。

- Android Studio 报 KSP 2.3.4 `Plugin was not found`：该版插件标记只有 pom、没有 Gradle module。`settings.gradle.kts` 改为直接解析 `symbol-processing-gradle-plugin`，并加阿里云仓库作备用。
- 去掉 `mail.imaps.ssl.trust=*`，改回系统信任库。
- IMAP 只返回 `RemoteHeader`，Room 实体留在 `data/mail`。删掉未使用的 `readUidValidity` 和 `cursorsForAccount`。
- `MailboxViewModel` 不再引用数据库 / IMAP 类型，观察、首拉、回写由 `MailApp` 传入。
- 本机已读 / 归档先记挂起项，库快照跟上后再放开，避免旧 Flow 把操作冲掉；改显示名不再重连 IMAP。
- `:app:compileDebugKotlin` 通过。

## 2026-11-18 01:50

修好过期账号在设置里消失、侧栏头像还在的问题。

- 设置「账号」以前只订 `AccountSettingsViewModel` 的目录。目录还停在 `Loading` 时页面什么都不画，侧栏却仍用邮箱会话里的账号，于是出现幽灵头像。
- 设置列表现在直接读 `MailboxViewModel.savedAccounts`（样例不计入）。过期记在会话的 `reauthAccountIds` 里，账号行显示「登录已过期」和「重新登录」。
- 同一邮箱再次登录改为写回原记录的令牌或授权码，不再报「已经添加过」。成功后清掉过期标记并重新收信。头像仍留在侧栏，直到用户自己删除账号。

## 2026-11-18 02:10

登录成功的提示在锁屏解锁后会再弹一次。

- 「已添加账号」由 `savedTick` 驱动。这个计数留在 ViewModel 里，锁屏导致界面重建时 `LaunchedEffect` 会把同一次成功再执行一遍。
- 展示前先在 `ShownTick` 里认领这次计数。同一次成功只弹一次。失败提示和设置里的保存提示用同一套，避免同样被锁屏重放。

## 2026-11-18 03:05

审阅 Task 2.1 首拉与落库，结论写入 `docs/issues/审阅记录.md`。未改业务代码。

- 分层可以接着做 2.2：IMAP 未进 ViewModel，失败不清库，样例和真账号有闸门。
- 写增量之前要单独定契约：本机删除不要改 `remoteFolder`。这一列现在既是服务器夹，又被删除写成废件箱，会和废件箱里相同 UID 撞唯一索引，游标也会认错夹。
- 7 天与历史补齐是两段重复循环。历史补齐在截断前整批 FETCH。本机回写逐封更新，每次都让整表 Flow 再推一次。
- P0 的删除落库方式要单独点头后再动。

## 2026-11-18 03:18

按审阅修了 Task 2.1 的落库和首拉。未改任务勾选。

- 本机删除改记 `locallyDeleted`，`remoteFolder` 保持服务器夹。库从 version 1 迁到 2，旧的「夹被改成废件箱」的行改回主键里的夹名。
- 信封用 `ON CONFLICT(id)` 只更新信封列。本机回写只写已读、归档、本机删除，放进同一事务，并和同步共用一把写锁。类型和标签仍只留在内存。
- 7 天和历史补齐收成一个窗口函数。最近一阶段失败的账号不再补历史。全库到 50 封或预算用尽时，把这些账号的 `historySyncDone` 标上，不改最高 UID。
- 历史补齐先按 UID 截断，再取信封和标志。搜索只用收到日期。附件标记先不取。
- 挂起合并抽到 `LocalMailOverlay`。`:app:compileDebugKotlin` 与单元测试源码编译通过。`testDebugUnitTest` 仍是工程路径含「项目」导致的 ClassNotFound，测试没有真正跑起来。

## 2026-11-18 03:52

审阅 Task 0 壳层（`ui/shell`、`ui/nav`、`ui/detail`），结论写入 `docs/issues/审阅记录.md`。未改业务代码。

- 分栏、越界阻力和遮罩开合按布局 / 绘制阶段读状态，没有按每一帧重组。没有 P0。
- 手势把右栏收成全屏或从全屏拉回时，松手会立刻解除冻结，弹簧期间正文按每一帧宽度重排。点全屏按钮的路径会冻到动画结束。Task 3 / Task 5 之前应收口，这次只记录。
- `MailDetailPane` 有未使用的 `LocalDetailHandlesBack`。`UnavailableKind.Login` 没有构造点。全屏图标和「在新窗口打开」各写了一份 `icon()`。账号遮罩和分栏机制同包，壳层还依赖 `AccountUi` 与 `security.resolveInside`。

## 2026-11-18 04:10

按壳层审查修了全屏弹簧的右栏冻结，并清掉死代码和重复图标。账号遮罩没有搬出 `ui.shell`。

- `animateTo` 在全屏进度动画期间保持 `resizing`。手指离开时若弹簧还在走或即将开始，不再先解开。越界回弹仍松手就按当前栏宽重排。
- 删掉 `MailDetailPane` 里未使用的返回读取、`UnavailableKind.Login` 和对应文案。矢量路径收成 `pathIcon`。
- `SplitDragStateTest` 只断言同步的冻结状态。`:app:compileDebugKotlin` 通过。本机路径含「项目」时单元测试进程仍会 ClassNotFound。

## 2026-11-18 05:50

按列表与会话审查收紧重组范围，并让多选跟着当前可见行走。

- 列表改订 `MailboxPlace`（范围、板块），不再读 `MailboxChrome`。对话框草稿留在外层，行列表单独组合；行点击走同一份 `MailListActions`，没变的行可以跳过重组。
- 已读、标签、类型三种筛选写上之后，多选 id 只留下还看得到的信。多选模式保留，顶栏数量就是可见勾选数。
- 投影对全部邮件只扫一遍，勾选不写进行模型。同一分钟里信件、目录、账号、范围、板块和筛选都没变时，沿用上一份行、板块 id 和标签分组。
- `:app:compileDebugKotlin` 与单元测试源码编译通过。`testDebugUnitTest` 仍因工程路径含「项目」无法启动测试进程。

## 2026-11-18 06:20

修好全部账号下列表角标只露出字的一角。

- 小圆以前用 8.sp 却保留正文行高，字形沉到圆外，只在右下角露出头顶。
- 有账号头像时角标直接画那张图。同一条路径只解码一次，侧栏和列表共用，滑动时不按行重读文件。
- 没有头像时，字号和内边距按侧栏 48.dp / 14.sp 的比例缩小到 16.dp，并关掉字体内边距，两个字完整落在圆心里。
- `:app:compileDebugKotlin` 通过。

## 2026-11-18 06:30

加了临时记帧按钮，和邮箱逻辑分开。

- 调试包右上角有「记帧」。点一次开始，再点停止。停止时把超时帧和最慢的几帧写到 logcat 标签 `AinsmailFrame`，并追加到 `files/debug/frame-jank.log`。
- 回调里只加计数，不把帧率写进界面。按钮只在点击时重组。
- 入口只在 `MainActivity` 叠了一层。删 `ui/debug/FrameJankOverlay.kt` 和这层调用即可去掉。
- `:app:compileDebugKotlin` 通过。

## 2026-11-18 08:00

退回列表右缘纯色淡出，恢复按槽宽做的离屏淡出。

- 纯色盖层画在字形宽度上，不跟分界线走，也会挡住以后的底色动画。
- 代码回到槽宽离屏层加 `DstIn` 的那一版。字形按固定宽度测量，淡出仍跟着栏宽。

## 2026-11-18 08:10

淡出改成只重画右缘一条固定宽度的透明带。

- 字形仍按固定宽度测量，放进尺寸不变的层。槽宽变化时这一层不重录。
- 淡出和测量拆成两个节点。淡出挂在槽宽上，跟着分界线走，不再钉在字形末尾。
- 只有右缘那一条放进离屏缓冲，用透明度渐变把字变透明，背后的颜色可以透出来。带宽不随栏宽变化。
- `:app:compileDebugKotlin` 通过。

## 2026-11-18 08:20

暂时去掉随分界线移动的文字淡出，方便对照帧率。

- 姓名、标题、预览和顶栏标题不再画右缘渐变，也不再做那条离屏淡出。
- 文字仍按固定宽度测量并缓存字形，右缘只按当前槽宽裁切。
- `:app:compileDebugKotlin` 通过。

## 2026-11-18 08:40

对照之后选用右缘淡出，退回整行淡出。

- 120Hz 拖分界线：无淡出平均约 128 帧，右缘淡出约 115 帧，整行淡出约 104 帧。右缘比无淡出平均慢约 1ms，可以接受。
- 当前画法是右缘一条固定宽度的透明带，槽宽变化时不重录整行字形。整行离屏淡出不再使用。
- 代码退回「去掉淡出」的对照提交，恢复右缘淡出。

## 2026-11-18 09:14

审阅 Task 1 账号（`security`、`ui/account`、`ui/settings`，以及 `MailApp` 订阅登录成功的接线），结论写入 `docs/issues/审阅记录.md`。未改业务代码。

- 凭证仍留在加密文件，界面只见 `Account`，IMAP 仍走 `credentialsFor`。没有 P0。
- 根界面订了整份 `LoginUiState`，登录步骤会重组 `MailApp`。取消 Gmail 被 `catch (Exception)` 收成 `Rejected`。
- 设置 VM 里的账号列表只写不读，和 `savedAccounts` 各持一份。`ui.settings` 仍依赖 `ui.account` 的文案和选图。
- P1 等单独点头再改。任务清单未勾。

## 2026-11-18 09:35

按 Task 1 账号审查收口登录状态、取消路径和重复写回。未改任务勾选。

- 登录成功单独放在 `SavedLogin`。`MailApp` 只订这一份来清过期标记，打开登录框不再重组根界面。
- 取消 Gmail 会原样抛出协程取消，迟到的授权结果直接丢掉。Play 任务自己被取消仍记成失败，并收起等待框。
- 写入结果带上账号 id，QQ 和 Gmail 共用按地址写回。写失败先回到改之前的记录。空的 Gmail 令牌不再伪装成授权码缺失。
- 设置页不再自持一份账号列表，也不再额外读一次加密文件。失败文案、选图和密钥显隐离开登录包，QQ 和设置共用。重新登录会带上原来的地址和显示名。授权码不进实例状态。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。

## 2026-11-18 18:40

审阅 Task 2.1 首拉与落库（`data/imap`、`data/mail`、订库 / 挂起 / 回写、`MailApp` 装配），结论写入 `docs/issues/审阅记录.md`。未改业务代码。

- 没有 P0。删除列、冲突更新、历史截断和写锁仍然成立。
- 库 Flow 把整封信换进会话，类型、标签、预览、正文会被清掉。挂起期间旧主题还会盖住库里的新主题。
- 删账号只改加密文件。信头和游标还在，并计入 50 封；同一地址再添加会换成新 id，旧信和新信一起出现。
- P1 等单独点头再改。任务清单未勾。

## 2026-11-18 19:05

按 Task 2.1 审查收了库快照和删账号。未改任务勾选。

- 挂起表只留已读、归档、本机删除。库快照以库行为底，类型、标签、预览、正文从上一份会话抄过来。
- 删账号在首拉同一把锁里删掉信头和游标。最后一个账号先停订库再恢复样例，避免样例信被库推送换掉。
- 两个首拉窗口收成枚举。回写和换信列表按 id 查找。夹名同时认最后一段。未知夹名跳过并记日志。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。`testDebugUnitTest` 仍因工程路径含「项目」在启动测试类时 ClassNotFound，测试没有真正跑起来。

## 2026-11-18 19:53

完成 Task 2.2：增量、前台保活、已读回写。

- 库升到 version 3，信封增加 `messageId`，本机已读未回写记在 `seenPending`。冲突更新仍不覆盖已读、归档、本机删除和这个待回写标记。
- 当前账号或全部邮箱，加上当前板块对应的远程夹，按 UID 只取新信。存档不拉服务器。`UIDVALIDITY` 变化时只重建这一夹，并用 Message-ID 把归档标记套回去，窗口外、UID 没被占用的归档信留在库里。
- 前台对范围内每个账号保持一条 IDLE，盯当前远程夹；正在看存档时改盯收件箱。服务器没有 IDLE，或应用进入后台，改为 15 分钟。后台 WorkManager 只补已经有游标的收件箱，不弹通知。
- 一键已读仍只改当前可见未读，并 `STORE +FLAGS (\Seen)`。归档不移动服务器上的信。Gmail / QQ 的分类夹不进文件夹映射。
- 列表滚动、分界线拖动、遮罩弹簧期间只留最后一份库快照，停下来再应用到列表。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。`testDebugUnitTest` 仍因工程路径含「项目」在启动测试类时 ClassNotFound，测试没有真正跑起来。
- 下一步是第 3 项正文清洗。

## 2026-11-18 20:50

设置里增加「显示 → 收件人头像显示方式」。未改任务勾选。

- 全部邮箱列表右下角的收件账户小圆，可以改成连续同一账户只在第一封显示。中间换成另一个账户后再画。单个账号的列表本来就不画这个小圆。
- 默认仍是每封都显示。偏好写在本机 `ainsmail-display`，不进加密账号文件，切换时不收信。
- 比较用账号 id，放在列表投影里。行缓存换显示方式时整表重算，避免沿用上一份小圆。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-18 21:10

收件账户小圆增加第三种显示方式。未改任务勾选。

- 「相同账户连续相同寄件人合并展示」：同一收件账户里，连续相同寄件人只在第一封画小圆。寄件人变了，或收件账户变了，都重新画。
- 第二种的文案改成「相同账户连续邮件合并显示」。默认仍是每封都显示。寄件人按列表上的姓名比较。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-18 21:40

按 Task 2.2 审查收了保活退出和归档 UID。未改任务勾选。

- IDLE 改到单独线程。离开前台或换板块时立刻打断，上一轮连接关掉之后才开始下一轮。槽上的阶段和文件夹对 abort 线程可见。
- 后台同步不再因为一个已删除账号停掉后面的收件箱。已经同步过的范围不再先增量再 IDLE 各连一次。同一条连接只列一次文件夹。
- 窗口外留下的归档和本机删除改用负 UID，避免新代际复用正 UID 时继承归档标记。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-18 21:50

重写 `DevelopTask.md` 第 3 项「正文与阅读」。未改业务代码。

- 原 Task 3 把清洗落盘和 WebView 阅读平铺成一条。按大约每个任务 2000 行来看，整段大约 3000～4000 行，一次做完验收边界也不清。
- 改为 **3.1 拉取、清洗与落文件**（只取文本部分、安全 HTML、轻量 Markdown、路径与处理时间、优先洗当前这封、洗完再填列表预览）与 **3.2 阅读与单个 WebView**（默认 Markdown、空闲才创建一个 WebView、中途就绪不换当前这封、原版式按钮、分界线松手再画）。
- 外链图片默认占位，加载开关的参数在 3.1，按钮在 3.2。洗完前不补信头预览。删除的撤销仍归第 5 项，分类仍归第 4 项。

## 2026-11-18 22:16

在 `DevelopTask.md` 第 0 项下追加 **0.1 列表时间分隔**。未改业务代码。

- 分桶放在列表投影的 `scanRows`，和收件账户小圆同一次扫描。分隔是另一种列表条目，不进 `Mail` 和归约。
- 档位按顺序只取一档：7 天内「本周」，否则本月「一周前」，否则本年写月份，更早写年份。近 7 天跨月仍归「本周」。
- 手势不绑分隔线，视觉那一节只改线的样子。可与 3.1 并行，排在第 5 项之前。

## 2026-11-18 22:46

完成 Task 0.1 列表时间分隔。

- 分桶是 `timeBucket`：本地日期距今不超过 7 天归「本周」（跨月也一样，未来日期同样归入），否则本月「一周前」，否则本年写月份，更早写年份。`scanRows` 在档位变化时插入 `MailListEntry.TimeDivider`，空档不占一条。
- 列表模型从 `rows: List<MailRowUi>` 改成 `entries`。分隔有自己的 key 和 contentType，不进邮件行的测量和淡出，也不吸顶。多选、已读、删除仍只认邮件 id。同一分钟继续复用整份条目。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。`testDebugUnitTest` 仍因工程路径含「项目」无法启动测试类。

## 2026-11-19 11:44

「本周」改为与今天同一个自然周，不再从今天倒推 7 天。

- 自然周是周一到周日。跨月、跨年的那几天仍归「本周」。本周以外、仍在本月的归「一周前」。
- 列表日期和分桶都用邮件的绝对时刻，再按设备时区换算。手机设为北京时间时，看到的就是北京时间。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-19 11:53

显示设置增加「一星期内的日期」，并完成 Task 0.2。

- 默认仍是日期：今天显示时分，其余显示月日。相对关系下，今天、昨天用这两个词；同一自然周里更早的显示周一到周日。昨天跨周仍显示「昨天」。
- 周界与列表分隔相同，按设备时区的周一 0:00 到周日结束。偏好写在 `ainsmail-display`，切换时重算行和正文时间，不收信。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-19 12:13

今天的邮件两种日期模式都只显示时分，不再写「今天」。

- 相对关系从昨天开始：昨天，同一自然周里更早的仍是周一到周日。日期模式从昨天起仍是月日。
- `:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。未跑 `testDebugUnitTest`：工程路径含「项目」时测试类仍会 ClassNotFound。

## 2026-11-19 12:50

完成 Task 3.1：拉取、清洗与落文件。

- 库升到 version 4。信封增加正文目录、处理时间和列表预览。冲突更新不覆盖这三列。库里的预览非空时，快照不再用会话里的空预览盖掉。
- IMAP 另开一条连接，只取非附件的 `text/html` 和 `text/plain`，用 BODY.PEEK，不改服务器已读。有 HTML 就用 HTML，否则把纯文本收成简单 HTML。
- Jsoup 洗成安全 HTML，并抽出轻量 Markdown。外链图片默认换成占位，`loadRemoteImages` 留给 3.2。文件先写临时目录，成功再替换。失败留下已有文件和信头。
- 前台一次洗一封。打开还没洗好的信时插到队首，内容区显示「正在整理这封邮件」。洗完用 Markdown 纯文本开头填列表预览，详情直接显示 Markdown。样例信仍走内存正文。
- 删账号和 UIDVALIDITY 重建会清掉对应正文目录。`:app:compileDebugKotlin` 与 `:app:compileDebugUnitTestKotlin` 通过。清洗、落文件和快照合并的单测在 Gradle 之外跑过。`testDebugUnitTest` 仍因工程路径含「项目」无法启动测试类。
- 下一步是 3.2：默认 Markdown 阅读已经能看，WebView 和原版式按钮还没接。

## 2026-11-19 14:05

在 Task 0 下追加并完成 **0.3 正文长按选择**。

- 详情的主题、寄件人、时间和 Markdown 正文放进 `SelectionContainer`，长按弹出系统的复制和全选。
- 全屏按钮、右下角三颗按钮和「这封邮件不在了」不进选择。列表、分界线和清洗没动。
- `:app:compileDebugKotlin` 通过。

## 2026-11-19 16:00

撤回「详情里 Markdown 链接画成蓝色可点文字」这一版。

- 链接展示和系统浏览器打开仍归 3.2，与 WebView、原版式一起做，避免半成品解析器提前占坑。
- 详情继续把 `body.md` 当纯文本显示。3.2 第一条改回未勾。

## 2026-11-19 19:44

审阅 Task 3.1 拉取、清洗与落文件，结论写入 `docs/issues/审阅记录.md`。未改业务代码。

- 没有 P0。管道、清洗、落盘、优先打开和预览合并可以接着做 3.2。
- P1：详情在洗失败或读盘失败时可能长期停在 Waiting；IMAP 在未知 size 时用 `part.content` 整段物化。
- P1 等单独点头再改。任务清单未勾。

## 2026-11-20 00:36

按 Task 3.1 审阅收了详情失败闭环和正文读取上限。

- 打开未洗好的信会等到这一轮结束。失败显示「这封邮件暂时没有整理好」，过一会儿再试。登录过期则等到重新登录，不空转连 IMAP。
- 库标记已处理但文件读不到时，清掉处理标记并重新拉这一封。本机已删除的信不再进入后台洗涤队列。
- 文本只按流读到字数上限，并限制嵌套深度。连接显式开启分块拉取。清洗同一棵文档树生成 HTML 和 Markdown，父节点同色的藏词也会去掉。
- `var attempt = BodyAttempt.Failed` 会被推断成单独的失败类型，改成显式的 `BodyAttempt`。本机解析不了 Maven，这里没能跑成 Gradle 编译。

## 2026-11-20 00:40

收掉运行时的两条警告。

- 中文路径仍要 `android.overridePathCheck`。在 `gradle.properties` 里消掉这条实验选项提示。
- `SettingsSection.label` 的 `@StringRes` 明确标在构造参数和读取处，避免注解默认目标变化的警告。

## 2026-11-20 01:21

路径改为无中文后，重新跑了 `:app:testDebugUnitTest`。

- 单元测试仍在 `app/src/test`，含 3.1 的 `BodyCleanTest`（11）和 `BodyFilesTest`（4），全部通过。
- 合计 86 个，通过 85，失败 1：`SyncPolicyTest.archivedMailOutsideTheWindowIsKeptWhenUidIsFree`（Task 2.2 同步策略，与路径无关）。
- 失败点：新旧信 `messageId` 不同，但发件人、主题和时间相同，被 `preservationFallback` 对上，归档标记套到了窗口内新信上。
- 跑测时本机 `JAVA_HOME` 仍指向不存在的 `D:\Software\JAVA\JAVA11\`。

## 2026-11-20 01:27

用户级 `JAVA_HOME` 改为 `D:\Software\JAVA`（JDK 17）。机器级旧值仍是不存在的 `JAVA11`，用户级会盖过它；已经打开的终端要重开才看得到。

归档回套改为：这一封有 Message-ID 时只按 ID 配对，ID 不同就不当成同一封。没有 Message-ID 时才用发件人、主题和时间。窗口外、UID 空着的归档信仍留下，UID 改成负数。`SyncPolicyTest` 补了没有 Message-ID 时仍走兜底。`:app:testDebugUnitTest` 全部通过。

## 2026-11-20 04:21

完成 Task 3.2：两个 WebView 的阅读。

- 默认仍是 Markdown。链接按 `[文字](地址)` 画出，只认 http、https、mailto，点了用系统浏览器打开。长按选择还在。
- 进程里固定两份 WebView。没有按压、列表滑动、分界线拖动或遮罩动画时，空闲约半秒做一件事：先逐个创建，建满后再给隐藏的那份载 HTML。创建失败要等下一次重新空闲，不立刻重试。
- 打开时两份都还不能显示，这封钉在 Markdown，之后建好也不换。已经在用 WebView 时换信，主题和寄件人马上换，正文等另一份载完再换上。槽里已经是这封就直接换。
- 「按原版式查看」立刻进入进行中。创建和载入仍落在后续空闲窗口。成功后按钮消失，失败留在 Markdown 并提示。样例信没有 HTML，点了直接失败。
- 「显示这一封的图片」强制重洗，`loadRemoteImages` 覆盖文件。后台洗涤看到已处理仍跳过。正在用 WebView 时，等空闲再载进隐藏槽。
- 离开正文不销毁。后台满 2 分钟，或内存吃紧，两份一起释放，正开着的那封回到 Markdown。
- 拖分界线时 Markdown 按新宽度重排。两份 WebView 拖动中保持按下前的宽度，松手后再排。
- `:app:testDebugUnitTest` 全部通过，99 个。

## 2026-11-20 04:35

修两处原版式切不过去。

- 两份 WebView 都建好之后，`front` 仍是空的，换信被当成「还不能显示」钉回 Markdown。改成：打开时两份都还没建好才钉住；已经建好再打开另一封，交给隐藏槽去载。
- 「按原版式查看」切过去只剩标题，是正文被 `graphicsLayer` 淡掉，WebView 画不出画面；同时 `blockNetworkLoads` 把带 https 基址的正文收成空白页。隐藏槽改成挪出裁切区，只拦网络图片，并用界面 Context 创建 WebView。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 12:51

修 WebView 切过去之后正文仍是空白。

- 隐藏槽被挪出裁切区，父级 `clipToBounds` 又是一层 graphicsLayer。WebView 在可见区域为空时不把文档画进缓冲，载入回调仍报成功，挪回来也还是空的。
- 两份改为放在正文区同一位置、同一尺寸。隐藏的那份只设为不可见。创建时用软件层绘制，并打开屏外预光栅。
- 正文改为 `loadDataWithBaseURL(null, ...)`，不再用解析不了的 https 基址。还没挂上窗口或宽度为 0 时等一次布局再载。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 13:45

修宽屏换信后正文空白，以及 WebView 滚动掉帧。

- 宽屏换信会拆掉正文组合，WebView 被从窗口摘下，软件层的画面一起丢掉。正文 route 的 `contentKey` 固定为 `mail-detail`，换信改为就地替换，组合和 WebView 都留着。
- 去掉软件绘制，滚动回到硬件合成。看原版式时两份叠在同一位置，当前这份盖在上面，下一封在下面画完再换。看 Markdown 时两份不可见。
- 正文组合不再随邮件拆掉，Markdown 滚动按邮件 id 归零。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 15:05

清洗停在安全边界，不再剥掉排版。

- 原来只留少数标签，并清掉全部属性和行内样式，所以原版式接近纯文本。
- 现在留下结构、表格宽度、对齐、背景色、合并单元格和排版用的行内样式。脚本、框架、插件、表单控件、事件、`javascript:` 链接、样式表，以及样式里的 `url()` / `expression()` 仍然去掉。藏起来的、字号为 0、与背景同色的词也去掉。外链图片仍默认只留替代文字。
- 已经落盘的正文不会自动重洗。之后新洗的信，以及强制重洗的那一封，才用这套结果。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 15:10

设置里增加存储栏目。

- 「清除本地邮件缓存」删掉已下载的正文文件，并清掉处理标记和预览。信头、已读、归档和登录留着。
- 正打开的那封回到等待并重新获取。已经在看的原版式先撤下，避免继续显示删掉的内容。两份 WebView 还在，换到另一封时仍可载入。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 17:55

换信不再留着上一封的网页，正文按内容栏宽度排，页面补上底色。

- 换到另一封时，如果槽里还没有它，马上撤下当前 WebView，先显示这封自己的等待或 Markdown。新的一份载进另一槽，载完再换上。槽里已经有的仍直接换。
- 这次载入是刚打开的那封，并且两个槽都已经在，手指松开且没有滑动或拖分界线时立刻载。创建 WebView、原版式和图片的预载仍等约半秒。
- 阅读器不再按整屏宽度排。表格和图片限制在栏内，外面包一层会裁切的 FrameLayout。WebView 跟着当前栏宽走。圆形按钮留在 WebView 外面。
- 每个导航页在页面边界铺上底色。预测返回的动画这次不改。
- `:app:testDebugUnitTest` 全部通过。

## 2026-11-20 18:00

需求文档第 9 节改为两个 WebView。

- 去掉「全局只有一个」的写法。进程里固定两份，打开邮件时轮流显示，避免换信闪一下或正文空掉。
- 空闲创建与载入、换信先出文字再换网页、原版式按钮、分界线跟着栏宽走，以及验收和模块表里的相关句子，一并改成与现行设计一致。

## 2026-11-20 18:15

需求文档第 9 节按「不预测、一显一空」重写。

- 空闲时创建两个 WebView；未建好先用 Markdown。两个都建好之后，再打开的新邮件直接走 WebView，不再退回 Markdown。
- 一份显示时另一份空白待命。换信用待命槽加载，旧槽退到背后后错开清理。不预测下一封。
- 验收和流畅度条目改为与上述一致。

## 2026-11-20 18:25

需求文档补充：两槽建好后载当前信，再淡出 Markdown。

- 两个 WebView 都创建成功后，开始加载当前正打开的那一封 HTML，另一份空白待命。
- HTML 渲染好后，上层 Markdown 淡出消失完成交接；只淡 Markdown，不对 WebView 做整页透明或缩放。
- 验收与模块表同步。

## 2026-11-20 18:40

两个 WebView 建好后，自动载入当前邮件并淡出 Markdown。

- 空闲约 300ms 建第一份，再隔约 100ms 建第二份。两个都在之后，把当前打开的这一封载进其中一个槽，另一份保持空白。
- HTML 渲染好后只淡出上层 Markdown，WebView 不套透明或缩放。此后换信走空白待命槽，旧槽在下一次空闲再清，加载和清理不挤在同一次。
- 两个槽还没建好时仍用 Markdown。释放后回到 Markdown，重建完成再走同一条交接。
- `:app:testDebugUnitTest` 全部通过。


## 2026-12-13 05:10

撤回 Task 3.2 双 WebView 实现，更新需求与任务方案，准备以单复用 WebView 重做。

- 删除 `MailWebHost.kt`、`ReadingGate.kt`、`ReadingGateTest.kt`，清理 `MailDetailPane`、`MailboxViewModel`、`MailApp`、`MailNavHost`、`MailboxUiState`、`MailboxNoticeEffect` 中双槽与空闲轮询耦合代码。
- 完整保留混在 3.2 期间提交的非 3.2 成果：`PageSurface` 页面底色防透字、设置存储栏目清除本地邮件缓存、`BodyClean` 保留行内排版、Markdown 可点链接（`ReadingMarkdown` / `ReadingPieces` / `ExternalLink`）以及数据层 `readHtml` / `reloadImages`。
- 更新 `docs/prd/需求文档.md` 第 8.1、9、11.2、13、14 节及 `docs/tasks/DevelopTask.md`：改为单复用 WebView（`MutableContextWrapper` 绑定 Activity）+ `postVisualStateCallback` 首帧确认 + 宽表格自适应缩放 + 独立阅读器状态协调；并在 3.1 补记 `ImapTextFetch.readLimited` 循环读防截断与 `<style>` 安全清洗保留两项待修。

## 2026-12-13 05:27

完成 Task 3.1 两项修复：IMAP 文本流防截断与安全 `<style>` 样式表保留。

- 修复 `ImapTextFetch.kt`：`readLimited` 改为 `readLimitedChars` 循环按 8KB 小块读取直到 EOF 或 500,000 字符上限，避免网络分块流只返回第一块就截断长邮件，同时避免短邮件一次性分配 1MB 字符数组；新增 `ImapTextFetchTest`。
- 新增 `CssSanitizer.kt` 线性扫描 CSS 清洗器，升级 `BodyClean.kt`：用 `Jsoup.parse` 统一提取 `<head>` 与 `<body>` 中的 `<style>`，保留布局与 `@media` / `@supports` 响应式规则，拦截 `@import`、`@font-face`、`url()`、`image-set()`、`expression()`、`javascript:`、反斜杠转义绕过、`position:fixed` 与 `</style>` 闭合逃逸；行内样式复用同一安全值校验；Markdown 提取跳过 `<style>`，不把 CSS 泄露进正文或预览；补充 `BodyCleanTest`。
- `:app:testDebugUnitTest` 与 `:app:compileDebugKotlin` 全部通过。

## 2026-12-13 05:40

按新方案完成 Task 3.2：阅读与单个复用 WebView。

- **独立阅读器状态协调**：新建 `MailReaderState.kt`（纯决策状态机 `ReaderWebPolicy` + 不可变状态 `ReaderUiState` / `ReaderBodyState`）与 `MailReaderViewModel.kt`，将正文加载、Markdown/HTML 交接、图片重载与 WebView 调度全部迁出 `MailboxViewModel`（同时瘦身 `MailboxViewModel` 与 `MailboxUiState`）。
- **单复用 WebView 宿主**：新建 `MailWebHost.kt` 与 `MailHtmlWrapper.kt`。进程内固定维护单个 WebView，通过 `MutableContextWrapper` 挂载时绑定 Activity、摘除时切回 `applicationContext`；通过 `WebView.postVisualStateCallback`（加 250ms 兜底）确认首帧绘制完成后才回调交接；采用 `useWideViewPort` + `loadWithOverviewMode` + 无强锁 `initial-scale` 的 viewport，让 600px 固定宽表格邮件自动缩放到内容栏内并支持双指缩放。
- **零白屏交接与零根部重组**：`MailDetailPane` 将唯一 WebView 以 `View.VISIBLE` 置于底层（`TouchGatedFrameLayout` 在非原版式态拦截触摸 + `holdWidthUntilSettled` 保证分栏拖动 120fps 零重排、松手后重适配），上层不透明 Markdown/状态遮罩在首帧就绪后仅自身淡出 220ms；新建 `ReaderLifecycleEffect.kt` 与 `InteractionTracker`，将按压/滑动/分栏状态隔离在无 UI 子树的叶子 Composable 中。
- **精确识别外链图片**：`BodyClean` 为被拦截的 `https://` 外链图写入 `data-remote-img="1"` 占位标记，`StoredHtml.hasBlockedImages` 据此精确控制「显示这一封的图片」按钮显隐，纯文本邮件不再误显示。
- 新增 `ReaderWebPolicyTest`、`MailHtmlWrapperTest`，补充 `BodyCleanTest` 与 `BodyFilesTest`；`:app:testDebugUnitTest` 与 `:app:compileDebugKotlin` 全部通过（零警告）。


## 2026-12-13 12:20

从 `.cursor/skills` 精选导入 5 个 Android / Compose 官方技能到 `.agents/skills`：

- 导入：`jetpack-compose-performance`、`navigation-3`、`navigation-event`、`adaptive`、`edge-to-edge`（含各自 `references/` 目录及 `LICENSE.txt`）。
- 其余构建升级、XML 迁移、Glance 小组件、Play Billing 与 Credential Manager 等技能未导入；`anr-audit-and-fix`、`r8-analyzer`、`android-profiler` 等留待后续对应阶段按需引入。

## 2026-12-13 12:52

修复 Gmail 多账号无法选号，以及首拉串行阻塞与容错问题。

- **Gmail 支持选择账号**：`GoogleAndroidLogin` 增加 `accountPickerIntent()`（`AccountPicker` + `com.google` + `alwaysShowAccountPicker = true`）及 `authorizationRequest(account)`；新增 Gmail 时在 `AccountLoginViewModel` / `AccountLoginLayer` 中先拉起 Google 账号选择器再把选定账号传给 `AuthorizationClient.authorize()`，不再被 Play 服务静默复用上次授权账号；设置页「重新登录」直接传入原邮箱定向续期。
- **并发首拉与容错隔离**：`MailFirstSync.syncAll` 改为按账号并发执行 7 天首拉，避免不可达账号（如无 VPN 时 `imap.gmail.com:993` 超时或连接中断）阻塞其他账号（如 QQ）；辅助文件夹（草稿/已发送/已删除）异常不再拖垮整账号首拉；`ImapHeaderFetch` 补齐单封信头与地址解析容错；同步日志附带 `provider` 标识。
- **重登触发与状态一致性**：`AccountWrite.Saved` 区分新增与覆盖（`updatedExisting`），同邮箱重新登录走 `MailboxViewModel.onCredentialsUpdated` 必触发重新拉信（不局限于 `reauthAccountIds`）；`AccountBook.shared` / `SecretStore.shared` 进程内共享单例，避免配置变更或授权返回重建 Activity 时与 ViewModel 实例分裂。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 13:18

修复双栈网络下 Gmail IMAP 建连失败、详情页 WebView 视口被底部按钮裁切，以及 WebView 已就绪时切信仍闪出 Markdown 的问题。

- **IMAP 双栈 IPv4 优先与 SNI/主机名校验**：`ImapSession` 新增 `connectWithDualStackFallback` 与 `SniVerifiedSslSocketFactory`，在双栈网络（如仅代理 IPv4 的旁路由/路由器环境）下优先连接解析到的 IPv4 并对原始域名发送 TLS SNI 及执行系统 `HostnameVerifier` 校验，失败时再回退默认解析，解决 Angus Mail 取首条不可达 IPv6 导致 `Software caused connection abort` 的问题。
- **详情页 WebView 全高度展示**：去掉 `MailDetailPane.SingleWebViewSlot` 外层的 `.padding(bottom = bottomClearance)`，让 WebView 占满标题行以下全部垂直空间，右下角按钮浮于内容之上；`MailHtmlWrapper` 底部滚动留白增至 `96px`，保证滚到底部时末行不被遮挡。
- **消除 WebView 已就绪时的 Markdown 闪烁**：`ReaderBodyState` 新增 `LoadingHtml`，`ReaderWebPolicy` 新增 `isExpectingHtml`；当 WebView 已建好且目标邮件正文已就绪时，切信直接以纯底色等待 HTML 首帧完成并切入（失败或 WebView 释放时仍无缝回退 Markdown），不再先闪 Markdown 或等待文案；补充 `ReaderWebPolicyTest`。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 13:43

新增手动刷新按钮（位于「记帧」旁）并按方案 B 实现详情页原生标题与正文联动滚动。

- **手动刷新**：`MailLiveSync` 新增 `refreshScope`（按账号并发增量拉取），`MailboxViewModel` 新增可复用的 `refresh()` 与 `refreshing` 状态（重试未首拉成功账号 + 拉取已就绪账号最新增量，后续可直接接下拉刷新）；`MailApp` / `MainActivity` 将临时「刷新」胶囊并排放在右上角「记帧」左侧；`ImapSession` 收紧双栈连接超时并补充 IPv4 回退日志。
- **详情页原生标题联动滚动（方案 B）**：新增 `DetailHeaderScrollState`（`DetailHeaderScroll.kt`），`MailDetailPane` 通过自定义 `LinkedHeaderBodyLayout` 保持 WebView 始终全高度测量、仅在 placement 阶段按 `headerOffsetPx` 平移（滚动零重组、零重排）；`TouchGatedFrameLayout` 接管首段单指纵向拖动与惯性并在标题收起后无缝移交 Chromium 原生惯性，保留双指缩放、横滑与长按选词；Markdown / 等待态标题同步并入同一纵向滚动流；新增 `DetailHeaderScrollTest`。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 14:19

补齐详情页从正文底部惯性滚回顶部时自动续接展开标题，并将「刷新 / 记帧」两个临时按钮移至底部居中。

- **回顶惯性续接展开标题**：`TouchGatedFrameLayout`（`MailWebHost.kt`）绑定子 WebView 的 `OnScrollChangeListener`，在 Chromium 原生回顶惯性滚动期间实时估算向上速度（并在离手时记录短距兜底速度）；当 `scrollY` 冲到 `0` 且标题仍处于收起态时，立刻把剩余速度交接给 `OverScroller` 平滑展开原生标题，消除停在标题下方的截断感；摘除与销毁时清理监听。
- **底部居中临时按钮**：`MailApp` / `MainActivity` 将「刷新」与「记帧」移至 `Alignment.BottomCenter` 并适配 `navigationBarsPadding()`，避开顶部栏位。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 14:23

在「设置 → 显示」中新增邮件外链图片加载偏好（默认不自动加载，可切换为自动加载）。

- 新增 `RemoteImageStyle`（`Block` / `AutoLoad`），持久化写入 `DisplayPreferences`（`ainsmail-display`，默认 `Block`，并收口为进程单例 `DisplayPreferences.shared`）。
- `DisplaySettings` / `SettingsScreen` 复用 `ChoiceGroup` 展示「不自动加载图片 / 自动加载图片」单选组。
- `MailBodyPipeline` 洗涤新邮件时读取该偏好决定是否保留安全外链图；`MailReaderViewModel` 打开此前已落盘但曾拦截外链图的邮件时，若用户已开启自动加载，先零等待显示已缓存正文再异步自动补洗外链图并就地刷新 WebView。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 14:37

按 Gmail 单滚动引擎思路重构详情页标题与 WebView 联动滚动，彻底消除双 Scroller 接力顿挫。

- **单引擎滚动架构**：移除 `TouchGatedFrameLayout` 里约 250 行触摸拦截、`VelocityTracker` 与 `OverScroller` 接力逻辑；WebView 始终 `MATCH_PARENT` 并作为全页唯一滚动引擎，仅通过 `OnScrollChangeListener` 将真实 `scrollY` 同步给 `DetailHeaderScrollState`，原生标题通过 `graphicsLayer { translationY = -headerOffsetPx }` 在绘制阶段平滑跟随，从底甩回顶全程沿 Chromium 同一条 120Hz 物理曲线滚动，不再卡在标题下或顿一下。
- **1:1 顶部占位与宽表格独立缩放**：`MailHtmlWrapper` 改用 `width=device-width, initial-scale=1.0, user-scalable=yes` 保证 `.ainsmail-header-spacer` 永远 1:1 对齐原生标题高度（`MailWebHost.onHeaderMetrics` 按 `mailId` 精确同步每封信测量后的标题高度）；固定宽表格（如 600px）仅对内部 `.ainsmail-mail-content` 计算并应用 CSS `zoom`（配合横向滚动），不影响顶部与底部占位。
- **标题区拖动直通**：`MailDetailPane` 通过窗口坐标 `forwardHeaderDragToWeb` 将原生标题区的上下拖动与甩动直接转发给 `webHost.scrollBy` / `flingBy`，无平移反馈抖动且保留长按选词；同步更新 `DetailHeaderScrollTest` 与 `MailHtmlWrapperTest`。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 14:51

修复息屏超过 2 分钟触发后台 WebView 释放后，亮屏回到详情页永久退回 Markdown 且「按原版式查看」持续失败的竞态 Bug。

- **根因**：后台满 2 分钟后 `ReaderLifecycleEffect` 触发 `reader.onWebReleased()` 并挂起在 `withFrameNanos { }`（息屏期间没有 vsync 帧）；`onWebReleased()` 递增 `idleTick` 使空闲调度在后台 300ms 后唤醒，误将尚未销毁的旧 `webView` 判为已创建（`policy.webCreated = true`）；直到用户再次亮屏首帧到来，`withFrameNanos` 才恢复并执行 `webHost.destroy()` 把底层 `webView` 置空，导致状态机与宿主彻底失步，后续点击「按原版式查看」因 `webView == null` 永远失败。
- **修复**：`ReaderLifecycleEffect` 增加 `appForeground` 门控，后台期间禁止创建/加载 WebView；后台释放时不等待 `withFrameNanos` 直接销毁实例；`LoadHtml` 派发前补上 `!webHost.isCreated` 防御性对齐；`MailDetailPane` 在 WebView 重建后自动重放当前邮件的 `headerHeightPx` 给 `MailWebHost`。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 14:58

将宽屏邮件详情页的全屏按钮从右上角移至右下角浮动按钮列的最下方。

- `MailDetailPane` 将 `SplitFullscreenButton` 并入右下角操作列（位于编辑按钮之下、整列最下方），同时移除标题区原先为避让右上角全屏按钮预留的右侧额外边距，并把宽屏全屏按钮计入底部滚动留白 `actionClearance`。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 15:21

宽屏拖动分界线时冻结详情页标题区测量宽度，与 WebView 保持一致，松手后再一次性重排换行。

- `MailDetailPane.DetailHeaderContent` 复用 `.clipToBounds().holdWidthUntilSettled()`，拖动期间标题按按下前宽度保持排版并按当前栏宽裁切，松手停稳后再重测宽度与高度并同步更新 WebView 顶部占位。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 15:27

修复 `HoldWidth.kt` 在有界高度约束下把包裹内容高度的子组件撑成整屏高度的 Bug。

- `HoldWidth.kt` 原本用 `if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height` 上报高度，导致挂上 `holdWidthUntilSettled()` 的 `DetailHeaderContent` 被强行撑成整屏高度，并把整屏高度传给了 WebView 顶部占位。改为直接使用 `placeable.height`，全屏子组件仍保持满屏，标题区恢复真实内容高度。
- `:app:testDebugUnitTest` 与 `:app:installDebug` 全部通过并已安装至真机。

## 2026-12-13 15:32

同步更新 `docs/prd/需求文档.md`（版本 0.4），消除与最新实现逻辑不一致的过时描述。

- 更新第 2、4.2、5.2、7.7、8.1、9.1～9.3、11.2 及第 13 节验收：补齐 Gmail 多账号选号、多账号并发首拉与双栈回退、手动刷新入口、宽屏默认 40%/60% 与分界线拖动冻结标题与正文宽度、正文全屏按钮移至右下角操作列最下方、显示设置外链图片自动加载开关、WebView 前台门控与后台直接释放、已就绪切信零 Markdown 闪烁，以及 Gmail 单引擎标题联动滚动与宽表格正文独立缩放策略。

## 2026-12-13 15:56

完成 Task 3.1 / 3.2 代码审查并按 4 阶段全量修复审查发现的 9 项 Bug、5 项架构问题与 3 项性能/细节优化。

- **HTML/CSS 清洗与包装**：`CssSanitizer` 对 `position: fixed` 先做转义解码并兼容 `! important` 空格，修复辅助平面码点代理项截断；`BodyClean.removeHidden` 改为 $O(N)$ 单遍 DFS 透传背景色，兼容大写 `HTTPS://` 外链图；`MailHtmlWrapper` 宽度扫描跳过 `<style>`、`<img>`、`max-width` 与百分比，并在正文后追加 `#ainsmail-guard` 尾置保护样式防止邮件 CSS 破坏单引擎滚动与顶部占位。
- **阅读器状态机与单 WebView 宿主**：`ReaderWebPolicy` 新增 `expectHtmlOnOpen` 与 `activeLoadAllowsImages` / `onLoadCancelled`，修复 Markdown → HTML 淡出交接失效闪白屏、自动加载图片并发吞重载及取消泄漏 token；`MailWebHost` / `MailDetailPane` 修复宽屏同标题切信 `onGloballyPositioned` 不重触发导致的白屏死锁、旧 `scrollY` 顶飞新标题、长按选词拖动误滚底层正文、分栏停稳标题高度重适配与 `FadingMarkdownCover` 滚动位跳顶；`ReaderLifecycleEffect` 去掉后台释放对 Compose 重组的依赖，后台超时与后台 `onTrimMemory` 直接在主线程释放 WebView。
- **并发安全、单连接刷新与依赖收口**：`MailBodyPipeline.resume` 改由 IO 协程单线程清空退避集合；`SniVerifiedSslSocketFactory` 全重载强制设置 `SNIHostName` 并将 `AuthenticationFailedException` 纳入鉴权失败判定；`MailLiveSync.watch` 支持首轮拉取完成回调，移除冗余 `refreshScope`，手动刷新单条连接直入 IDLE；`AccountLoginViewModel` 入口同步防重入且不再跨挂起持有 `Activity`；新增 `AppGraph.shared` 统一持有长生命周期依赖，避免配置变更后与 ViewModel 实例分裂。
- 补全 `ReaderWebPolicyTest`、`MailHtmlWrapperTest`、`BodyCleanTest` 回归用例；`:app:testDebugUnitTest`（115 项）与 `:app:compileDebugKotlin` 全部通过。


## 2026-12-13 17:15

补齐 Gmail Play 静默续期机制，统一收口所有 IMAP 建连路径，消除访问令牌每 55 分钟过期即提示重新登录的问题。

- **Play 静默授权封装**：在 `GoogleAndroidLogin.kt` 新增 `GmailSilentRefresh` 与 `authorizeGmailSilently(context, email)`，复用 `gmailAuthorizationRequest` 并支持传入 `ApplicationContext`（兼顾前台与后台同步）；严格区分需用户交互（`hasResolution` / 缺少 Gmail 范围 / 鉴权类 `ApiException` → `NeedsInteraction`）与网络/超时等临时故障（`TransientFailure`，不误报登录失效）。
- **并发防重入与写回**：新建 `GmailTokenRefresher.kt`，按 `accountId` 加锁并在锁内二次校验最新凭证，合并并发续期请求后写回 `AccountBook.updateGmailAccess`；若服务器拒签后 Play 仍返回同一旧令牌则直接上报需重登，避免死循环。
- **统一 IMAP 连接入口**：新建 `ImapConnector.kt`，统一处理本地过期先续期、未过期被服务器拒签后强制续期重连一次；通过 `AppGraph` 注入 `MailFirstSync`、`MailLiveSync`（含 `InboxSyncWorker` 后台定时拉取）与 `MailBodyPipeline`，消除多处重复的取凭证与建连样板代码。
- 新增 `GmailTokenRefresherTest`（6 项）与 `ImapConnectorTest`（5 项）；`:app:testDebugUnitTest`（126 项）与 `:app:compileDebugKotlin` 全部通过。

## 2026-12-13 17:28

重写 `DevelopTask.md` 第 4 项「分类与标签池」并同步更新 `docs/prd/需求文档.md`（版本 0.5）。未改业务代码。

- 将 Task 4 拆分为 **4.1 标签池引擎、本地持久化与管理**（纯离线：衰减/晋升/复活纯函数引擎、Room v4→v5 `tag_words` 表与分类状态列、移除 `LocalMailOverlay` 临时内存抄写、多选打标弹窗补已有词选择、设置新增「标签」管理栏目）与 **4.2 DeepSeek 分类管道、提示词与队列调度**（在线模型接入、Prompt 加固、并发队列、退避/鉴权暂停与「分类中」精细化展示）。
- 确认 DeepSeek V4 官方 OpenAI 兼容接口（`https://api.deepseek.com/chat/completions`）与默认模型 `deepseek-flash` 保持不变，调用时显式关闭思考（`thinking: {"type": "disabled"}`）并启用低温度与 JSON 输出格式以追求速度与成本控制。
- 修正需求与边界：自动分类仅限收件箱及已归档原收件箱邮件（跳过草稿、已发送、已删除）；待定池采用邮件时间 + 24 小时去抖 + 乱序保护 + `max(平均间隔 + 5 天, 7 天)` 静默阈值；多选不同类型新增词对齐「一词只属一类一池」；标签匹配忽略大小写复用原写法；陈旧池允许手动删除；未配密钥或鉴权/余额暂停时不显示「分类中」；手动定类、清正文缓存及 `UIDVALIDITY` 重建均保持单封不重复请求。

## 2026-12-13 17:38

完成 Task 4.1：标签池引擎、本地持久化与管理。

- **标签池纯函数引擎**：扩展 `TagCatalog.kt`（含忽略大小写键 `normalizeTagKey` 与元数据字段），新建 `TagPoolRules.kt` 实现活跃 180 天滚动变陈旧、陈旧复用回活跃、待定 45 天淘汰、次数 ≥ 2 按 `max(平均间隔 + 5 天, 7 天)` 衰减（含邮件时间基准、24 小时去抖、乱序保护）、满 4 次晋升活跃，以及设置页手动增删规则；新增 `TagPoolRulesTest`（7 项）。
- **Room v4 → v5 与持久化不变量**：`MailHeaderEntity` 增加 `classificationState`（未分类/模型/手动），新建 `tag_words`（以 `normalizedName` 为主键保证一词只属一类一池）与 `app_meta`（保证起点词 `AI`、`同事`、`公司` 仅首次初始化一次，用户删光后不复活）；`MailLocalStore` 补齐词表观察、首次播种与衰减检查、手动定类、原子打标与级联删标；`SyncPolicy.reapplyPreserved` 同步回套分类与标签；启动与同步结束（`MailFirstSync` / `MailLiveSync` / `InboxSyncWorker`）触发轻量衰减检查。
- **状态收口与多选打标升级**：`LocalMailOverlay` 移除从内存抄写类型与标签的临时逻辑，改为按字段局部覆盖，避免标记已读/归档误盖数据库写入的分类与标签；`MailboxViewModel` 订阅 `tag_words` 流并持久化多选改分类与打标，`ReplaceCatalog` 自动清理筛选中已删除标签；`MailListDialogs` 多选打标弹窗补全已有标签点选，筛选与打标改用 `FlowRow` 换行排布；补充 `LocalMailOverlayTest`、`MailboxReducerTest`、`SyncPolicyTest`。
- **设置「标签」管理栏目**：`SettingsSection` 新增 `Tags`，新建 `TagSettingsViewModel`（通过轻量 `TagSettingsPort` 解耦数据层）与 `TagSettings`，按五类展示活跃/待定/陈旧三池，支持活跃与待定手动新增、三池手动删除（带确认框并级联清除邮件上该标签）。
- `:app:testDebugUnitTest`（136 项全过）与 `:app:compileDebugKotlin` 全部通过（零警告）。下一步是 Task 4.2 DeepSeek 分类管道与队列。

## 2026-12-13 18:45

重构正文洗涤管道为事件驱动、按账号分轨并发与文件夹复用模式，解决新邮件列表预览等待过久及逐封缓慢加载的问题。

- **事件驱动零延迟唤醒**：`MailLocalStore` 新增 `headersInserted` 与 `bodySaved` 两个 `SharedFlow` 信号（`upsertHeaders` / `replaceFolder` / `invalidateBody` / `clearMailCache` 自动触发 `headersInserted`；`saveBody` 触发 `bodySaved` 供 Task 4.2 下游分类管道直接衔接），彻底消除 `MailBodyPipeline` 原本最长 15 秒的空等轮询，空闲时零唤醒挂起。
- **复用只读文件夹与同夹批量预取**：`ImapTextFetch` 新增 `ImapTextFolderSession`，同一账号同一文件夹连续拉取正文时只 `EXAMINE` 一次，去掉逐封 `exists()` / `open()` / `close()`，并对同夹最多 12 封未洗邮件一次性批量预取 UID 句柄与 `BODYSTRUCTURE`（`FetchProfile.Item.CONTENT_INFO`）；若复用会话遇刚到达的新 UID 返回空则自动重开一次复查，避免误判缺失。
- **按账号分轨并发 + 性能闸门**：`MailDao` 新增 `UnprocessedMailRef` 精简查询；`MailBodyPipeline` 改为按账号并发（后台封顶 2 账号并行，用户点开的信不受后台名额阻塞并可在批内逐封抢占），消灭多账号穿插导致的反复 TLS 握手；Jsoup/CSS 清洗经 1 路 `Semaphore` 串行通过，防止多核飙频发烫。
- **静止态高频快照合批**：`MailboxViewModel` 在保留交互期 `SnapshotHold` 零打扰的同时，对静止态 100ms 内的突发数据库推送做合批发布（首封零延迟上屏），避免多封快速落盘触发高频整表重组。
- `:app:testDebugUnitTest`（136 项）与 `:app:compileDebugKotlin` 全部通过（零警告）。

## 2026-12-13 18:55

升级 IMAP 正文拉取至协议级批量 `UID FETCH` + 256KB 分块 + 跳过冗余 `text/plain` + 批量落盘事务，消除清缓存重拉时逐封串行 RTT 瓶颈。

- **单次分块 16KB → 256KB**：`ImapSession.kt` 将 `mail.imaps.fetchsize` 提升至 `262144`，常见现代 HTML 邮件单次往返拉完，不再切碎成多次串行 RTT。
- **纯内存选段跳过冗余纯文本**：`ImapTextFetch.kt` 新增 `planMimeTree` 与两阶段 `selectParts`，先纯内存扫描 MIME 结构树，有 `text/html` 时直接跳过 `text/plain` 不下载；同时将 `gb2312`/`gbk` 统一用超集 `GB18030` 解码防中文乱码。
- **同夹批量 `UID FETCH` 灌回**：`ImapTextFolderSession.fetchBatch` 通过 `IMAPFolder.doCommand` 先发 1 条 `UID FETCH <uids> (UID BODYSTRUCTURE)` 拿到整批结构，再按段号（如 `"1"`、`"2"`、`"1.2"`）分组下发 1～2 条批量 `UID FETCH <groupUids> (UID BODY.PEEK[section]<0.524288>)` 一次性流式灌回正文；`decodeTransferText` 对 512KB 截断的 Base64 尾端做 4 字符边界对齐裁剪，避免解码器整块抛异常；罕见 `message/rfc822` 嵌套或未命中响应自动回退单封拉取。
- **批量落盘事务**：`MailDao` / `MailLocalStore` 新增 `markBodiesProcessed` 与 `saveBodies`，`MailBodyPipeline` 每洗满 4 封合并为 1 次 Room 事务提交，列表整批刷出预览，且仍保留单许可 CPU 清洗限流与点击即时抢占。
- 扩充 `ImapTextFetchTest` 覆盖 RFC 3501 段号规划、附件跳过、Base64/QP/GB18030 与截断 Base64 恢复；`:app:testDebugUnitTest`（139 项）与 `:app:compileDebugKotlin` 全部通过（零警告）。

## 2026-12-13 19:08

按最新邮件拉取与调度优化方案同步更新 `docs/prd/需求文档.md`（版本 0.6）与 `docs/tasks/DevelopTask.md`。未改业务代码。

- **需求文档第 4.2、8、10.6、11.2、13、14 节**：补充按结构选唯一正文段（有 `text/html` 跳过 `text/plain`）、256KB 分块拉取、事件驱动零轮询唤醒（含 `bodySaved` 衔接 Task 4.2）、按账号分轨并发与文件夹复用、同夹批量 `UID FETCH` 与小批事务写盘、单路 CPU 清洗限流、点开优先插队抢占、以及交互期暂缓 + 静止态短时快照合批等最新实现思路。
- **DevelopTask.md 第 3.1 与 4.2 节**：同步修订 3.1 的正文拉取、分块解码、事件驱动批量洗涤与预览刷新描述，并在 4.2 明确由 `bodySaved` 事件零延迟唤醒分类队列。

## 2026-12-13 19:10

在 `docs/tasks/DevelopTask.md` 的 Task 5 之前追加特殊任务「专项：结构性链路检查（Task 5 之前）」，作为进入手势与视觉动效前的全链路结构体检占位（具体链路设计待 Task 4.2 完成后再定）。未改业务代码。

## 2026-12-13 19:15

对 Task 4.1（标签池引擎、Room v5 持久化、本地状态收口、多选打标与设置「标签」栏目）完成全面代码审查，输出审查报告等待确认修复范围。未改业务代码。

- 发现 6 项必须修复问题：删标后 `ReplaceCatalog` 与 `ReplaceMails` 竞态导致筛选锁死空列表；多选持久化并发乱序写库及 `pendingLocal` 异常/拒绝后永久卡死；`observeCatalog` 绕过 `SnapshotHold` 在滚动期触发全表重算；全选已含该标签邮件重复打标导致内存词池与库分裂；列表打标与设置新增弹窗的错误提示被 `AlertDialog`/键盘遮挡且缺少防重入；筛选标签匹配区分大小写。
- 发现 5 项架构/可维护性问题与 4 项性能/细节优化点（含 `TagCatalog.find` 在列表投影中的 $O(M \times T \times W)$ 扫描与 `rowid ASC` + `REPLACE` 导致芯片跳位）。

## 2026-12-13 19:27

完成 Task 4.1 代码审查全量修复（6 项 Blocker、5 项架构重构与 4 项性能/细节优化）。

- **领域模型与纯函数收口**：`TagCatalog` 增加 `sanitizeTagName`（统一清洗控制字符与 `\u001f` 分隔符）及 `by lazy` 规范键索引（`find`/`poolOf` 降至 $O(1)$），删掉废方法 `withPending`；`TagPoolRules` 新增 `planBatchTagAddition`（含 `AlreadyTagged` 分支）收口 `MailboxReducer` 与 `MailLocalStore` 重复打标校验，删掉未接入生产的 `removeManualTag`。
- **持久化与查询优化**：`MailHeaderEntity` 统一复用 `sanitizeTagName`；`MailDao` 新增两列轻量投影 `MailTagRef` 替代删标 `SELECT *`，`tag_words` 改为 `ORDER BY lastUsedAt DESC, normalizedName ASC` 消除 `REPLACE` 改 `rowid` 导致的跳位，`deleteTagWord` 返回受影响行数；`MailLocalStore.applyManualTag` 复用 `planBatchTagAddition` 并返回 `Boolean`，`sweepTagCatalog` 增加 5 分钟短时节流。
- **状态一致、串行写库与滚动零打扰**：`MailboxReducer` 修复删标竞态锁死筛选（`ReplaceCatalog` 直接按词表裁剪 `selectedTags`）、重复打标不再改词池，以及 `ToggleTagFilter` / `matchesFilters` 忽略大小写匹配；`LocalMailOverlay` 移除冗余 `hasTypeOverride` 并新增精准字段回滚 `withoutMatching`；`MailboxViewModel` 抽离 `MailboxStorePort` / `MailboxSyncPort` 收拢构造参数，引入 `Channel` 单消费者串行写库及失败回滚，并将 `observeCatalog()` 纳入 `SnapshotHold` 门控。
- **界面解耦与弹窗内联提示**：将 `MailLabels.kt` 迁至顶层 `ui` 包消除 `ui.settings`/`ui.shell` 对 `ui.mailbox` 的跨包依赖；`MailListDialogs` 抽离共享 `TagPoolGroupSection` 与独立 `ExistingTagsPicker` 并改为内联错误提示（清理 `Notice.Tag*` 死分支）；`TagSettingsViewModel` / `TagSettings` 增加内联错误、防重入 `saving`、异常 `Log.w`、弹窗草稿下沉与可保存删除词名。
- 补全 `TagPoolRulesTest`、`LocalMailOverlayTest`、`MailboxReducerTest` 回归用例；`:app:testDebugUnitTest`（143 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。

## 2026-12-13 19:45

完成 Task 4.1 二次复审与 5 项补充修复。

- **解除串行写库网络阻塞**：`MailboxViewModel.persistLocal` 将 `sync.pushSeen` 从本地串行 `writeQueue` 拆出独立异步派发，避免慢网络/超时 IMAP 建连阻塞后续本地分类、打标、删除与归档写盘。
- **消除样例切真账号状态泄漏**：`MailboxReducer` 的 `UseRealAccounts` 同步清空样例 `catalog`、`selectedTags`、`readFilter` 与 `typeFilter`。
- **弹窗状态单一事实源**：将 `addingPool` 收口进 `TagSettingsUiState`，移除 `TagSettings` 跨挂起 `onAdded` 回调，修复保存中旋转/折叠导致弹窗无法关闭的问题。
- **语义与性能微调**：`MailLocalStore.deleteManualTagWord` 恢复幂等删除语义；`TagPoolRules.planBatchTagAddition` 提前 `AlreadyTagged` 判断并去掉重复查表；`MailboxViewModel.setSnapshotPaused(false)` 合并 `heldCatalog` 与 `heldSnapshot` 单次 `publish()`；`MailboxReducer` / `MailboxProjection` / `MailListDialogs` 预计算 `selectedTagKeys` 避免循环内重复归一化。
- 补充回归断言；`:app:testDebugUnitTest`（143 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。


## 2026-12-13 20:05

完成 Task 4.2：DeepSeek 分类管道、提示词与队列调度。

- **可替换分类器与 DeepSeek 实现**：新建 `data/classify/MailClassifier.kt`、`ClassificationPrompt.kt`、`DeepSeekClassifier.kt`。请求 `https://api.deepseek.com/chat/completions`，默认模型 `deepseek-flash`，显式关闭思考（`thinking: {"type": "disabled"}`）、启用 `response_format: {"type": "json_object"}` 与低温度 `0.1`；密钥与模型名读自 `SecretStore`，`DeepSeekConfig.toString()` 与日志均不输出密钥原文。
- **提示词与严格响应校验**：按五类分段输出活跃/陈旧/待定池（按 `lastUsedAt` 降序并设软上限防 Token 膨胀），邮件元数据与轻量 Markdown（约 6000 字符代理项安全截断并注明 `[正文已截断]`）以 `<<<EMAIL_DATA_START>>>` / `<<<EMAIL_DATA_END>>>` 包裹并中和伪造边界防 Prompt 注入；严格校验返回必须为五类中文名之一（不静默兜底重点）及 0～3 个清洗去重标签。
- **分类范围、幂等与原子落库**：`TagPoolRules` 新增纯函数 `planModelClassification`；`MailDao` / `MailLocalStore` 新增 `unclassifiedInboxMails`、`findClassifiableMail` 与事务写回 `commitModelClassification`，仅自动分类收件箱（含已归档原收件箱）且未删除、未分类、Markdown 已落盘的邮件，锁内二次校验 `classificationState == 0` 防并发覆盖手动定类；`SecretStore` 新增 `secretsChanged` 信号流。
- **事件驱动分类管道 `MailClassificationPipeline`**：监听 `bodySaved` 零延迟唤醒与 `secretsChanged` 即时重载配置，空闲时零轮询挂起；默认单并发（最高 2 并发），`MailReaderViewModel.openMail` 打开未分类信自动插队优先分类（正文未洗好时保留优先位待 `bodySaved` 触发）；网络/超时/429/5xx 走全局指数退避并在恢复联网/回前台重置，401/402/模型不可用暂停队列并仅上报一次提示，引入 `configGeneration` 防止旧密钥在途错误误停新配置，连续无效输出仅暂搁单封避免拖垮队列。
- **列表「分类中」精细化**：`MailboxViewModel` 通过窄端口 `MailClassifyPort` 订阅分类状态并纳入 `SnapshotHold` 门控；仅当已配置有效密钥、未处于鉴权/余额/模型暂停态且收件箱未分类信未被暂搁时显示安静的「分类中」；`MailboxNoticeEffect` 补齐三类暂停提示文案。
- 新增 `ClassificationPromptTest`、`DeepSeekClassifierTest`、`MailClassificationPipelineTest`，扩充 `TagPoolRulesTest` 与 `MailboxReducerTest`；`:app:testDebugUnitTest`（159 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。下一步是 Task 5 之前的专项结构性链路检查。


## 2026-12-13 20:32

完成 Task 4.3：分类调优、待定标签收集 A/B、AI 近义词整理与 Token 消耗统计。

- **共享 DeepSeek 客户端与 Token 统计**：新建 `DeepSeekClient.kt`、`model/AiSettings.kt` 与 `data/prefs/AiPreferences.kt`。统一封装 DeepSeek JSON 请求（显式关闭思考、`response_format: json_object`、低温度）与 `usage` 解析（兼容 `prompt_cache_hit_tokens` / `prompt_cache_miss_tokens` 及 `prompt_tokens_details.cached_tokens`），持久化累计请求数、总输入、命中缓存输入、未命中输入与总输出，支持设置页查看缓存命中率及一键清零。
- **提示词升级**：更新 `ClassificationPrompt.kt`，固定系统规则置顶以利前缀缓存命中，补充 2～4 字短词粒度示范，提供常规模式与方案 A「积极收集」模式两档打标规则；新增方案 B 批量归纳与 AI 近义词整理提示词及严格解析器。
- **动态并发、前 N 封窗口与方案 A/B 协同**：`MailClassificationPipeline` 支持 1～10 动态并发（默认 4）与收件箱最新 N 封窗口限流（可选 20/30/50/100/全部，默认 30；超窗邮件不自动请求也不显示「分类中」，点开仍可按需插队）；默认采用方案 A（活跃+待定满 15 词自动切回关闭），切换方案 B 时立即进入 `PausedForBootstrap` 暂停常规分类，待自动或手动批量归纳建池完成后自动恢复常规分类。
- **标签池 AI 工具与原子近义词合并**：`TagPoolRules` 新增纯函数 `planDiscoveredPendingTags` 与 `planTagPoolMerge`（活跃 > 陈旧 > 待定，陈旧+待定合并复活为活跃，待定+待定计数累加满 4 自动晋升活跃，级联重写并去重邮件标签）；`MailDao` / `MailLocalStore` 补齐窗口查询、补标落库、新词入池与合并事务；新建 `TagPoolAiService` 并在设置「密钥」页与「标签」页接入完整交互。
- 新增 `TagPoolAiServiceTest`，扩充 `ClassificationPromptTest`、`DeepSeekClassifierTest`、`TagPoolRulesTest`、`MailClassificationPipelineTest`、`MailboxReducerTest`；`:app:testDebugUnitTest`（166 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。


## 2026-12-13 20:42

优化 Task 4.3 标签收集交互：解耦独立收集开关与方案 A/B，并新增「最新邮件重新整理标签」。

- **开关与方案 A/B 解耦**：`AiSettings` 拆分 `TagCollectionConfig(enabled, scheme)` 与 `TagCollectionScheme(AggressivePerMail, BatchBootstrap)`；`AiPreferences` 分别持久化开关与方案（兼容迁移旧键），方案 A 达量自动关闭或方案 B 归纳完成均仅关闭独立开关，保留用户所选方案；设置「标签」页改为顶部独立 `Switch` + 下方方案 A/B 互斥胶囊。
- **消除方案 B 静默跳回困惑**：`TagPoolAiService` 暴露 `bootstrapRunning` 与 `bootstrapResults` 流，`TagSettingsViewModel` 实时订阅后台自动归纳进度与结果摘要，用户切换方案 B 时能直接看到「正在批量归纳…」及归纳出的新词清单。
- **新增「最新邮件重新整理标签」**：`TagPoolRules` 新增 `planMailRetag`（保留原分类并按最新标签池替换旧标签，已留用标签不重复触发待定计次）；`MailDao` / `MailLocalStore` 补齐 `classifiedInboxMailsInWindow` 与原子事务 `commitRetagMail`；`TagPoolAiService` 抽离共享并发引擎 `runBatchTagPass` 供补打与重打复用；设置「标签」页增加带二次确认的「最新邮件重新整理标签」按钮。
- 补充 `TagPoolRulesTest`、`TagPoolAiServiceTest`、`MailClassificationPipelineTest` 回归用例；`:app:testDebugUnitTest`（167 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。



## 2026-12-13 23:57

调整邮件列表行的标签位置：将标签（及等待分类时的「分类中」）从第一行时间左侧迁至内容预览下方的第四行，并改为左对齐。

- **列表行布局调整**：`MailRow.kt` 的 `MailRowTextBlock` 将第一行右侧收口为仅展示时间戳（`timePlaceable`），发件人可见槽宽改为 `actualWidth - timePlaceable.width - MetaGap - dotPlaceable.width`，使第一行文字仅受时间戳挤压并在时间戳左侧淡出，不再被标签挤压。
- **第四行标签左对齐与零重排**：有标签或处于「分类中」时在预览下方新增第四行，与标题、预览齐左排布（`Arrangement.spacedBy(6.dp)`），并复用 `zeroReflowFadeText` 保持宽屏拖动分界线零重排及窄栏右缘平滑淡出；无标签且非分类中时不占额外高度。
- **标签芯片边界修整**：`MailRowDecor.kt` 移除 `TagChip` 原先为右对齐服务的内置 `padding(start = 4.dp)`，并将待定池虚线描边按半线宽内缩绘制，避免靠左贴边或底部被 `clipToBounds` 裁切。
- 同步更新 `docs/prd/需求文档.md` 第 6.2 节；`:app:compileDebugKotlin` 与 `:app:testDebugUnitTest` 全部通过（零警告）。


## 2026-12-14 00:01

调整邮件列表第四行左对齐标签的排列顺序：移除原先为右对齐服务的倒序（`asReversed()`），改为按池优先级从左到右排列。

- **标签投影排序**：`MailboxProjection.kt` 新增 `projectRowTags`，取消 `mail.tagNames.asReversed()` 并按 `TagPool.ordinal` 稳定排序（活跃 → 陈旧 → 待定），确保左对齐时活跃标签始终在左、虚线待定标签在右，且同池内保持原顺序。
- **单测与文档**：在 `MailboxReducerTest.kt` 新增 `projectedRowTagsPlaceActiveLeftAndPendingRightWhilePreservingPoolOrder` 回归用例；同步更新 `docs/prd/需求文档.md` 第 6.2 节。
- `:app:compileDebugKotlin` 与 `:app:testDebugUnitTest` 全部通过（零警告）。


## 2026-12-14 00:39

调整列表时间分桶为「近三天 / 本月更早」与昨天/前天相对称呼，并修复打开未读邮件不自动标记已读的问题。

- **列表时间分桶与近期日期显示**：`TimeBucket.kt` 将原先按自然周划分的「本周 / 一周前」改为按「近三天 / 本月更早」划分（与今天同年同月且不早于前天归「近三天」，同年同月更早归「本月更早」，月份作为强分割，跨月的昨天/前天直接归上个月或去年；绝对日期与相对日期共用同一分桶），同步清理不再使用的 `sameCalendarWeek`；`MailboxProjection.formatMailTime` 相对模式下改为仅对昨天/前天显示「昨天」「前天」，更早显示月日；同步更新 `strings.xml` 显示设置文案与 `DevelopTask.md` 0.1/0.2 描述。
- **打开未读邮件自动标已读**：新增 `MailboxIntent.MarkMailRead(id)`，纳入 `LocalMailOverlay.writesLocalMail()` 与 `MailboxReducer.markMailRead`（已读邮件幂等跳过）；`MailNavHost` 在点击打开邮件及 `MailDetailRoute` 载入时触发，复用既有本地落库（`seenPending`）与 IMAP `\Seen` 异步回写链路。
- 更新 `TimeBucketTest`、`WeekDateFormatTest` 并补充 `MailboxReducerTest.markMailReadUpdatesOnlyTargetUnreadMailAndWritesLocal`；`:app:compileDebugKotlin` 与 `:app:testDebugUnitTest` 全部通过（零警告）。


## 2026-12-14 00:46

对照 Task 4.2 / 4.3 最新逻辑，同步更新 `docs/prd/需求文档.md`（升至 0.7 版）与 `docs/tasks/DevelopTask.md`。未改业务代码。

- **需求文档第 2、6.3、10、13、14 节**：消除旧版「并发最多 2 默认 1」「所有池无匹配才新增」「无条件显示分类中」等过时描述，补齐短词粒度示范与前缀缓存置顶、1～10 并发（默认 4）、收件箱最新 N 封自动分类上限（默认 30，超窗点开按需插队）、待定标签收集（独立开关 + 方案 A/B 互斥）、补打无标签/最新邮件重整理标签、AI 智能整理近义词合并及 Token 缓存命中统计。
- **DevelopTask.md 第 4 节**：同步修订第 4 节总览（三段划分）、4.2 与 4.3 验收描述，消除独立开关与方案 A/B 互斥修改前留下的旧表述，并将专项链路检查的前置节点更新为 Task 4 全部收口。


## 2026-12-14 00:57

重排 `docs/tasks/DevelopTask.md` 后续开发阶段顺序（未改业务代码）：

- **Task 5（细节补足与体验闭环）**：将自建聚合、顶部持续引导提示条体系、设置页梳理、列表/详情信息结构补足及临时入口转正前置，避免后续视觉与手势返工；同步将自建聚合从「本期不做」移出。
- **Task 6（UI、页面与静态样式收束）**：将原 Task 6 中的静态样式、深浅色与 WebView 底色融合及 Credential Manager 弹窗评估拆出，独立成静态视觉收束阶段。
- **Task 7（全链路缺陷检查）**：保留为独立检查占位，具体检查行为待 Task 6 完成后再构思。
- **Task 8（手势与交互闭环）** & **Task 9（动效与光影润色）**：分别承接原 Task 5 手势与原 Task 6 动效/光影条目；「本期不做」顺延为 Task 10。


## 2026-12-14 01:16

完成 Task 4.2 / 4.3 全面代码审查并按计划全量修复（8 项 Bug、4 项架构重构与 5 项性能/细节优化）。

- **领域规则与去抖加固**：`AiSettings` 抽离统一批量样本上限纯函数 `effectiveBatchTagLimit`（「全部(0)」与「100」统一收敛到 60，消除倒挂与魔数双写）并下沉 `HaltReason` 消除 `ClassificationHaltKind` 镜像映射；`TagPoolRules` 支持 `recentTriggersByKey` 堵住 `DESC`/并发乱序分类时同日连发旧信绕过 24h 去抖的问题，聚合同 `keep` 合并摘要并抽离差异计算 helper；`MailDao` 批量补打/重打标外层改按 `timeMillis ASC` 返回；`MailLocalStore` 维护有界会话级触发时间戳、`commitRetagMail` 标签无变更跳过写库，并收口重复类型解析与播种样板。
- **DeepSeek 客户端与提示词**：`DeepSeekClient` 通过 `Job.invokeOnCompletion` 响应协程取消中断 `HttpURLConnection` 并在异常路径 `ensureActive()`，未知 HTTP 400 转为 `InvalidOutput` 避免全队列无限退避，修复 `parseRetryAfterMs` 乘法溢出；`ClassificationInput` 新增 `lockedType` 在不破坏 `system` 前缀缓存的前提下锁定原分类供补标/重打标复用；`ClassificationPrompt` 补齐批量归纳代理项安全截断与 JSON 解析 helper。
- **管道调度与 AI 服务互斥**：`MailClassificationPipeline` 修复方案 B 自动归纳临时失败永久卡死（退避重试并在联网/回前台复位）、优先插队仅在真实发射后出队且超窗失败自动重入退避重试、「全部」模式动态扩大扫描限额突破 40 封死角、同波并发传输失败仅计一次退避步进、新增 `Offline` 状态隐藏离线「分类中」以及 `runWithWorkersPaused` 供外部整理排空在途 worker；`TagPoolAiService` 合并为单把 `actionMutex` 并联动排空管道、半途遇 401/402/BadModel 透出 `haltReason`、传入 `lockedType`、`TOOL_MAX_TOKENS` 放宽至 1024；抽离 `MailClassificationWiring.kt`。
- **投影、装配与设置页收口**：`MailboxProjection` 将分类窗口收集并入 `scanRows` 单遍扫描并在已降序时跳过 $O(N \log N)$ 排序；`MailAppPorts.kt` 承接根界面 Port 装配；`SecretsViewModel` 收口 `AiPreferences` 订阅，并发滑块改在 `onValueChangeFinished` 提交并 `remember` 复用 `NumberFormat`；`TagSettings` / `TagSettingsViewModel` 在 AI 工具运行期间禁用手动增删并展示半途中断原因。
- 扩充 9 项回归单测覆盖上述全部缺陷；`:app:testDebugUnitTest`（176 项全过）与 `:app:compileDebugKotlin`（零警告）全部通过。

## 2026-12-14 01:21

调整邮件列表时间分栏，去掉「近三天」分组标题显示：

- 移除 `TimeBucket.RecentThreeDays`，`timeBucket()` 对与今天同年同月且在今天/昨天/前天范围内的邮件返回 `null`；仅「本月更早」、同年其他月份与更早年份保留时间分栏。
- `MailboxProjection.scanRows` 仅在分桶非空且发生变化时插入 `MailListEntry.TimeDivider`，近三天邮件直接顶格展示，无分栏线。
- 同步更新 `TimeBucketTest` 与 `docs/tasks/DevelopTask.md`，`:app:testDebugUnitTest` 全部通过。
