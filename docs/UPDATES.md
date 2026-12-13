# App updates / 应用更新

## Use / 使用

While parked, disconnect CarPlay and stop the CarWith self-test before updating. Open
**检查更新** on the main screen for a manual check; the page checks once when opened and
the button retries. **Update notifications** defaults to enabled. It checks at startup,
then after a successful check waits at least 24 hours before checking again while the main
screen is foregrounded and the connection is idle. A failed check retries after one hour
when idle. A newer release opens a dismissible dialog with its notes; **更新** opens the
existing update screen, while **稍后**, Back, or tapping outside dismisses that version for
the current app session. If a connection or self-test is active, the check and prompt wait
until the main screen is idle. Turning **更新提示** off suppresses automatic checks and
dialogs; manual checks continue to work. Nothing is downloaded or installed automatically.

**更新频道** defaults to **自动**. Automatic checks query Gitee and GitHub together: Gitee
has six seconds to answer, and a reachable GitHub is compared for up to six more seconds;
if Gitee is unavailable or has no usable release, GitHub gets up to 45 seconds.
**GitHub** and **Gitee** select one source directly. **包含预发布版本** defaults to enabled
and is remembered. Manual checks and update prompts share the saved channel and preview
setting. Read the release
notes, tap **下载更新**, then **安装更新**. Android asks you to confirm installation.

更新前请停车、断开 CarPlay 并停止 CarWith 自检。在首页打开 **检查更新** 可手动查询；页面打开时
自动查询一次，按钮可重试。**更新提示** 默认开启：应用启动时查询；成功后，首页处于前台且连接空闲时
至少间隔 24 小时再查一次，失败后空闲一小时重试。发现较新版本后弹窗显示发行说明；点 **更新** 会打开
现有更新页面，点 **稍后**、返回键或弹窗外部会在本次应用进程中暂不重复提示该版本。连接或自检进行时，
查询和弹窗都会等到首页空闲后再继续。关闭 **更新提示** 会停用自动检查和弹窗，但手动检查仍可用；不会自动
下载或安装。

**更新频道** 默认为 **自动**：同时查询 Gitee 和 GitHub。Gitee 最多等六秒，GitHub 再用最多六秒参与
版本比较；Gitee 不可用或没有可用版本时，GitHub 最多等 45 秒。也可固定选择 **GitHub** 或 **Gitee**。
**包含预发布版本** 默认开启并记住选择。手动查询和更新提示共用已保存的频道与预览设置。查看说明后依次点击 **下载更新**、**安装更新**；最终仍由 Android 系统请求确认。

Channel, preview and prompt preferences share the `updates` preferences file. The channel
defaults to automatic and the prompt defaults to enabled. The notification checker calls
`UpdatePreferences.fetchForPrompt`; manual checks call `UpdatePreferences.fetchConfigured`.
Both use the same `ReleaseSourceSelector` and source selection rules.

频道、预览和提示设置保存在同一个 `updates` 偏好文件中。频道默认自动，提示默认开启。更新提示查询使用
`UpdatePreferences.fetchForPrompt`，手动查询使用 `UpdatePreferences.fetchConfigured`，两者共用
`ReleaseSourceSelector` 和来源选择规则。

## Sources and release selection / 来源与发行版本

- GitHub: public releases for `wangxso/mcarplay`, read through GitHub's public Releases API.
- Gitee: public Gitee API v5 releases for `wangxs12/mcarplay`. The app sends no Gitee token.
  The release list supplies tag, body, prerelease and release ID; attachment size and
  `browser_download_url` come from `/releases/{release_id}/attach_files` because the release
  list does not include size.
- Automatic selection starts Gitee and GitHub together. Gitee is bounded to six seconds and
  GitHub gets a six-second comparison window while Gitee answers; when Gitee fails or has no
  usable release, GitHub gets up to 45 seconds. HTTP errors, anonymous API limits,
  malformed responses, timeouts and an empty usable release list fall back to GitHub.
  A manually selected Gitee channel reports its error instead of silently changing sources.
- Both sources must provide exactly one standard APK named `mcarplay-<base-version>.apk`
  (or the matching full test-tag name) and a SHA-256 digest or `SHA256SUMS.txt`. Releases
  are ordered by numeric `vX.Y.Z[-test.N]` tags. Drafts, malformed tags, duplicate APKs
  and releases without a checksum are skipped.
- Stable-only mode uses GitHub's `/releases/latest` endpoint and filters Gitee releases.
  Gitee lists are read in pages of 50, up to 10 pages; stable-only search stops at the first
  stable release or a short page. A stable version sorts after test releases with the same
  base version.
- `ReleaseSource` implementations keep provider URL validation separate. Forks must update
  both provider endpoints and allowed download paths before distributing builds.

GitHub：使用 `wangxso/mcarplay` 的公开 Releases API。
Gitee：使用 `wangxs12/mcarplay` 的 Gitee API v5 公开发行列表；APK 不包含 Gitee 令牌。
发行列表提供标签、说明、预览状态和 release ID；附件大小及 `browser_download_url` 另从
`/releases/{release_id}/attach_files` 获取，因为发行列表不包含大小。
自动模式同时启动 Gitee 和 GitHub 查询。Gitee 最多等待六秒；Gitee 有结果时，GitHub 再用最多六秒参与
版本比较。Gitee 失败、超时或没有可用发行项时，GitHub 最多等待 45 秒。HTTP 错误、匿名 API 限流、
响应异常或超时都会回退到 GitHub。手动固定 Gitee 时会显示错误，不会暗中切换来源。

两个来源都必须提供唯一标准 APK `mcarplay-<基础版本>.apk`（或与测试标签匹配的文件名），并提供 SHA-256
digest 或 `SHA256SUMS.txt`。版本按 `vX.Y.Z[-test.N]` 数字比较；草稿、异常标签、重复 APK 或缺少校验值的发行项
会跳过。正式版优先级高于相同基础版本的测试版。正式版模式使用 GitHub `/releases/latest` 并在 Gitee 列表中筛选；
Gitee 列表按每页 50 项、最多 10 页读取；正式版搜索在找到第一个正式版或遇到短页时停止。Fork 发布前须同时修改
`GitHubReleaseSource`、`GiteeReleaseSource` 的仓库端点和下载路径校验。

## Publishing to the mirror / 发布到 Gitee 镜像

The signed release workflow publishes `dist/release/` to GitHub only. Gitee publishing runs
in the Gitee Go pipeline `.workflow/release-pipeline.yml`: after the GitHub release exists,
run **Gitee Release Upload** with the pipeline variables `TAG` (for example
`v0.1.9-test.2`) and `BASE_VERSION` (for example `0.1.9`). The pipeline downloads the same
signed APK, `SHA256SUMS.txt` and `signing-certificate.txt` from the GitHub release, checks
the APK SHA-256, generates the release notes from `CHANGELOG.md`, then creates or updates
the matching Gitee release with the `release@gitee` plugin. That plugin uses the
repository's Gitee credentials, so this path does not need `GITEE_TOKEN`. Android build and
signing stay in GitHub Actions; Gitee Go only mirrors the already-signed files. The
`tools/publish_gitee_release.py` helper remains for local or manual publishing with
`GITEE_TOKEN`. See [Gitee mirror and pipeline setup](GITHUB_SETUP.md#gitee-mirror-and-pipeline).

签名发行工作流只把 `dist/release/` 发布到 GitHub。Gitee 发布由 Gitee Go 流水线
`.workflow/release-pipeline.yml` 完成：GitHub release 创建后，用流水线变量 `TAG`（如
`v0.1.9-test.2`）和 `BASE_VERSION`（如 `0.1.9`）运行 **Gitee Release Upload**；流水线从 GitHub
release 下载同一批签名 APK、`SHA256SUMS.txt` 和 `signing-certificate.txt`，校验 APK SHA-256，
从 `CHANGELOG.md` 生成发行说明，再用 `release@gitee` 插件创建或更新同标签 Gitee Release。
该插件使用仓库自身的 Gitee 凭据，因此这条路径不需要 `GITEE_TOKEN`。Android 构建和签名仍只在
GitHub Actions，Gitee Go 只镜像已签名文件。`tools/publish_gitee_release.py` 仍用于本地或手动
发布（需要 `GITEE_TOKEN`）。配置见 [Gitee 镜像与流水线](GITHUB_SETUP.md#gitee-mirror-and-pipeline)。

If the Gitee Go pipeline cannot be used, download the exact signed files and release notes
from GitHub and upload them to the matching Gitee tag without rebuilding or resigning. Verify
the APK checksum and certificate report before publishing.

如果暂时不能使用 Gitee Go 流水线，可从 GitHub 下载同一批正式签名文件和发行说明，再上传到相同 Gitee 标签；
不要重新构建或签名。发布前核对 APK 校验值和证书报告。

## Versioning and ordering / 版本与顺序

- Tagged GitHub builds record the tag as `BuildConfig.RELEASE_TAG`. Local reproduction:
  `./gradlew -Pmcarplay.releaseTag=v0.1.2-test.1 :app:assembleStandardDebug`.
- An older/local build with no known release tag can update to a higher base version; it
  cannot order previews within its own base. Open the selected release page for manual review.
- Equal Android versionCodes between preview iterations are allowed after tag comparison;
  lower versionCodes are rejected. Numbered development builds and the `remote` flavor cannot
  use standard release APKs as interchangeable updates.

GitHub 标签构建会把标签记录到 `BuildConfig.RELEASE_TAG`；本地复现命令如上，标签必须匹配应用基础版本。
缺少发行标签的旧版/本地包只能自动更新到更高基础版本，无法判断同基础版本的预览序号，请打开发行页确认。
标签顺序明确时允许相同 Android versionCode 的预览迭代，禁止降级。带构建序号的开发包和 `remote` 调试版不能与标准 APK 互换。

## Verification and privacy / 校验与隐私

Downloads accept only HTTPS asset paths for the configured repository. GitHub redirects are
limited to GitHub and its asset CDN; Gitee redirects allow only `gitee.com` and its exact
download host `foruda.gitee.com`. APKs are bounded to 100 MB and the declared asset size.
SHA-256 comes from GitHub's asset digest when available, or from `SHA256SUMS.txt`; Gitee
releases require the checksum asset. A colocated checksum detects corruption or asset
mismatch, but is not an independent signature.

Before enabling installation, and again before opening the installer, the app verifies
SHA-256, package name, release versionName/versionCode, minSdk and equality of the installed
and downloaded signing certificates. Any mismatch stops the flow. Certificate rotation is
not supported. Android performs the final install checks and the user must confirm. The app
does not upload artifacts or install updates automatically.

GitHub and Gitee receive ordinary network request information, including the IP address.
Gitee checks are anonymous. The app uploads no diagnostics, pairing data or signing secrets.
Logs record automatic check failure type/code and never include release notes, pairing data
or temporary signed download URLs. Manual downloads belong to UpdateActivity; closing it
cancels work. Backgrounding has no persistent-download guarantee, and process death does not
resume a download or install. Automatic release checks run only while the main screen is
foregrounded and the connection is idle; there is no background service or silent install.

下载只接受所选仓库的 HTTPS 资产地址。GitHub 跳转仅允许 GitHub 及其资产 CDN；Gitee 跳转限定在 `gitee.com` 和
准确下载主机 `foruda.gitee.com`。APK 不超过 100 MB 或发行项声明大小。GitHub 优先使用资产 digest，否则读取
`SHA256SUMS.txt`；Gitee 必须有该校验文件。同源校验只能发现损坏或资产错配，不是独立签名。

启用安装按钮前及启动安装器前都会校验 SHA-256、包名、发行版本、minSdk 和签名证书；任何不匹配即停止。
暂不支持证书轮换。最终由 Android 执行安装检查并要求用户确认。应用不会上传产物或自动安装更新。
GitHub 与 Gitee 会收到包括 IP 在内的普通网络请求信息；Gitee 请求匿名发送。应用不会上传诊断、配对数据或签名密钥。
日志只记录自动检查错误类型/代码，不记录发行说明、配对数据或临时下载 URL。退出更新页会取消下载；切到后台不保证持续下载，
进程结束也不会恢复任务。自动发行查询只在主界面前台且连接空闲时运行；没有后台服务或静默安装。

## Acceptance / 验收

Offline tests cover notification defaults and persistence, legacy preference migration, channel
coexistence, Activity recreation, connected/disabled suppression, retry timing, release ordering,
prompt dismissal, background-thread checks, both JSON parsers, automatic Gitee-to-GitHub fallback
for errors/empty lists/timeouts, trusted URLs, bounded downloads, hashes and package/version/signer
rejection. Device acceptance is separate: install two same-key increasing releases, try Gitee
offline/rate-limited fallback, reject wrong hashes/packages/versions/signatures, and confirm checks
wait during a CarWith connection. Record phone, OS, receiver and observed behavior before claiming
device compatibility.

离线测试覆盖更新提示默认值/持久化/旧设置迁移、频道共存、Activity 重建、连接中/关闭时抑制、失败重试、版本顺序、
提示关闭、后台线程查询、两个 JSON 解析器、Gitee 错误/空列表/超时回退、可信地址、下载边界、哈希及包名/版本/签名拒绝。
手机验收需单独完成：使用同一密钥安装递增版本，测试 Gitee 断网/限流回退，拒绝错误哈希/包名/版本/签名，并确认 CarWith
连接期间等待检查。声明设备兼容前须记录手机、系统、接收端及实际表现。
