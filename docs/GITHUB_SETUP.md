# GitHub Upload and APK Builds

[English README](../README.md) | [中文说明](../README.zh-CN.md)

## Upload the source

1. Run `python3 tools/prepare_upload.py` from the repository root.
2. Create an empty GitHub repository, then upload the contents of
   `dist/github-upload/`. If using `dist/mcarplay-source.zip`, extract it first;
   uploading the ZIP alone does not install the source or workflows.
3. Include `.github/workflows/`, `.gitignore`, `.gitattributes`, `.editorconfig`,
   the Gradle Wrapper JAR and both `gradlew` scripts. Do not upload the enclosing
   folder as an extra directory: `README.md` must be at the repository root.
4. Commit the files. The **Android CI** workflow runs on branch pushes and PRs.
   If Actions is disabled, enable it under repository settings. You can also
   choose **Actions → Android CI → Run workflow**.
5. After a successful run, download `mcarplay-debug-<run number>` from **Artifacts**.
   Extract it to obtain the APK and `SHA256SUMS.txt`. No secrets are needed.

The upload script uses an explicit source-file allowlist. It preserves file
permissions, refuses symbolic links, and omits caches, keystores, local SDK
settings, reference APKs, logs and media captures. Keep personal fixtures and
credentials outside source directories. The original local research APK is left
on disk but is ignored and excluded from the upload package.

## Configure stable signing

Choose your own release signing key and back it up. A debug-signed APK and a
release-signed APK cannot update each other directly; switching certificates
requires uninstalling the old app, which can remove its local settings.

Generate a key outside the repository, using interactive password prompts:

```bash
mkdir -p "$HOME/.config/mcarplay"
keytool -genkeypair -v \
  -keystore "$HOME/.config/mcarplay/mcarplay-release.jks" \
  -alias mcarplay -keyalg RSA -keysize 4096 -validity 10000
```

Encode the file for the `KEYSTORE_BASE64` secret:

```bash
# macOS: copy the encoded value to the clipboard, without printing it.
base64 -i "$HOME/.config/mcarplay/mcarplay-release.jks" | tr -d '\n' | pbcopy

# Linux: paste this output directly into the repository secret.
base64 -w 0 "$HOME/.config/mcarplay/mcarplay-release.jks"
```

Under **Settings → Secrets and variables → Actions → New repository secret**, add:

| Secret | Meaning |
| --- | --- |
| `KEYSTORE_BASE64` | Entire encoded keystore, not its path |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | `mcarplay`, or your chosen alias |
| `KEY_PASSWORD` | Password for that private key |

Secrets belong in **Secrets**, not repository variables or source files.
The workflow restores the key into the runner's temporary directory and removes
it in its final cleanup step. PR builds never restore release-signing material.

For a local signed build, use `keystore.properties.example` as a template or set
`MCARPLAY_KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` in the
environment. Then run:

```bash
./gradlew -Pmcarplay.requireReleaseSigning=true :app:assembleStandardRelease
```

## Publish a release

Release gate: add the exact version entry to `CHANGELOG.md` and record the applicable
device evidence in `docs/CARWITH-ENTRY-FINDINGS.md` before pushing its tag. A tag push
publishes immediately and the in-app updater offers prereleases by default.

1. Update `appVersionName` in `app/build.gradle.kts` for each new version.
2. Commit that change, then create and push a matching tag. Use `v0.1.0` for a
   regular release or `v0.1.0-test.1` for a test prerelease. The base version in
   either tag must match `appVersionName`. A local tag that has not been pushed
   does not trigger GitHub Actions.
   Before committing, add the tag's exact `## [v0.1.0-test.1]` (or stable tag)
   heading and nonempty release notes to `CHANGELOG.md`. The workflow extracts
   that entry for the release body and rejects missing or duplicate entries.
3. **Signed APK** checks the tag, tests and lint, builds a signed APK, verifies
   its signature, and publishes it with checksums and a certificate report in
   GitHub Releases. Tags ending in `-test.N` are marked as prereleases; the APK
   keeps the base `appVersionName`.
4. Download the APK and check its SHA-256 and certificate before distributing it.

Manual **Signed APK** runs upload artifacts only; they do not create a release
when run on a branch. Reusing an existing release tag does not overwrite its assets;
publish a new version for an update. Signed artifacts are kept for 30 days;
release assets remain available until removed from the release.

The optional `-Pmcarplay.buildNumber=N` suffix is available for local signed
development builds (`N` is 1–9999). Tag workflows use the base version.
Do not mix numbered development builds and stable builds of the same base version
when testing Android upgrade ordering.

Tag builds also record the release tag for the [in-app updater](UPDATES.md).
Retain `mcarplay-<base>.apk`, `SHA256SUMS.txt`, `signing-certificate.txt` and the same
signing key. Forks must update the GitHub and Gitee `ReleaseSource` endpoints and allowed
asset paths before distributing APKs that check for updates.

标签构建同时记录应用内更新所需的发行标签。请保留 `mcarplay-<base>.apk`、
`SHA256SUMS.txt`、`signing-certificate.txt` 和同一签名密钥。Fork 发布前须同时修改 GitHub/Gitee
`ReleaseSource` 端点及允许的资产路径。

## Gitee mirror and pipeline

The signed tag workflow publishes only to GitHub. The Gitee mirror is produced by the Gitee
Go pipeline `.workflow/release-pipeline.yml`:

1. Enable Gitee Go for `wangxs12/mcarplay` and add a Gitee Go environment
   variable `MCARPLAY_GITEE_TOKEN` (mark it sensitive; Gitee reserves the `GITEE_`
   prefix) with the Gitee personal access token's **`projects` scope**.
2. Create a pipeline from `.workflow/release-pipeline.yml`.
3. After the GitHub release is published, run the pipeline with the variables `TAG` (for
   example `v0.1.9-test.3`) and `BASE_VERSION` (for example `0.1.9`).
4. The pipeline downloads the same signed APK, `SHA256SUMS.txt` and
   `signing-certificate.txt` from GitHub, verifies the APK SHA-256, generates the release
   notes from `CHANGELOG.md`, and runs the tested
   `tools/publish_gitee_release.py` helper to create or update the matching Gitee release.
   The pipeline maps `MCARPLAY_GITEE_TOKEN` to the helper's `GITEE_TOKEN`.

Android build and signing stay in GitHub Actions; Gitee Go only mirrors the already-signed
files. The code repository mirror is a separate operation: configure Gitee's repository
import or pull mirror in the **GitHub → Gitee** direction. Do not build or sign the APK on
Gitee. The GitHub repository secret `GITEE_TOKEN` is optional and is only for manual or
local publishing.

### Manual fallback

If the Gitee Go pipeline is unavailable, download the signed APK, `SHA256SUMS.txt` and
`signing-certificate.txt` from the GitHub release and upload them to the matching Gitee
release in the web UI, or run the helper from a network with fast Gitee access. The helper
needs a Gitee personal access token with the **`projects` scope** in the shell environment:

```bash
python tools/release_notes.py --tag v0.1.9-test.2 --output /tmp/mcarplay-release-notes.md
GITEE_TOKEN=... python tools/publish_gitee_release.py \
  --tag v0.1.9-test.2 \
  --commit "$(git rev-parse v0.1.9-test.2^{})" \
  --notes-file /tmp/mcarplay-release-notes.md \
  --artifact-dir dist/release
```

Set `GITEE_TOKEN` through a secure prompt or secret manager; do not put its value in the
command line or shell history. The helper checks the APK checksum and certificate report,
skips an existing same-name attachment only after matching its downloaded SHA-256 and size,
and verifies replacement bytes before deleting stale attachments. It refuses to publish if
the token appears in release notes or any release file. The GitHub repository secret
`GITEE_TOKEN` is optional and is only for such manual or local publishing; the tagged
release workflow no longer uses it.

### Gitee 镜像与流水线

签名标签工作流只发布到 GitHub。Gitee 镜像由 Gitee Go 流水线
`.workflow/release-pipeline.yml` 生成：

1. 在 `wangxs12/mcarplay` 开通 Gitee Go，并在 Gitee Go 环境变量中添加
   `MCARPLAY_GITEE_TOKEN`（标记为敏感信息；Gitee 保留 `GITEE_` 前缀），使用带
   **`projects` scope** 的 Gitee 个人访问令牌。
2. 从 `.workflow/release-pipeline.yml` 创建流水线。
3. GitHub release 发布后，用变量 `TAG`（如 `v0.1.9-test.3`）和 `BASE_VERSION`（如 `0.1.9`）
   运行流水线。
4. 流水线从 GitHub 下载同一批签名 APK、`SHA256SUMS.txt` 和 `signing-certificate.txt`，校验
   APK SHA-256，从 `CHANGELOG.md` 生成发行说明，再运行已测试的
   `tools/publish_gitee_release.py` 创建或更新同标签 Gitee Release。流水线把
   `MCARPLAY_GITEE_TOKEN` 映射为脚本读取的 `GITEE_TOKEN`。

Android 构建和签名仍只在 GitHub Actions；Gitee Go 只镜像已签名文件。代码仓库镜像单独配置为
Gitee 从 **GitHub → Gitee** 拉取/导入，不要在 Gitee 上构建或签名 APK。GitHub 仓库 secret
`GITEE_TOKEN` 为可选项，只用于手动或本地发布。

### 手动备用发布

如果暂时无法使用 Gitee Go 流水线，可从 GitHub Release 下载签名 APK、`SHA256SUMS.txt` 和
`signing-certificate.txt`，在 Gitee 网页创建或打开相同标签的 Release 并上传；或在访问 Gitee
较快的网络中运行本地脚本。脚本需要 shell 环境中的 Gitee 个人访问令牌（**`projects` scope**）：

```bash
python tools/release_notes.py --tag v0.1.9-test.2 --output /tmp/mcarplay-release-notes.md
GITEE_TOKEN=... python tools/publish_gitee_release.py \
  --tag v0.1.9-test.2 \
  --commit "$(git rev-parse v0.1.9-test.2^{})" \
  --notes-file /tmp/mcarplay-release-notes.md \
  --artifact-dir dist/release
```

通过安全提示或密钥管理器设置 `GITEE_TOKEN`，不要把令牌值写到命令行或 shell 历史。脚本会核对
APK 校验值和证书报告；只有下载并比对 SHA-256 与大小后才跳过同名附件，替换时先上传并验证新文件，
再删除旧附件；发行说明或资产包含令牌也会拒绝发布。GitHub 仓库 secret `GITEE_TOKEN` 为可选项，
只用于这类手动或本地发布；标签工作流已不再使用。

## 中文快速操作

发布前提：先在 `CHANGELOG.md` 添加精确版本条目，并在
`docs/CARWITH-ENTRY-FINDINGS.md` 记录对应设备证据，之后才能推送标签。
推送标签即自动发布，应用内更新默认包含预发布版本。

1. 执行 `python3 tools/prepare_upload.py`，上传 `dist/github-upload/` **里面的内容**。
   若使用 ZIP，先解压；只上传 ZIP 不会自动构建。不要遗漏隐藏目录 `.github/`。
2. 上传后进入 **Actions → Android CI → 成功运行 → Artifacts**，下载并解压测试 APK。
   此流程无需签名配置。
3. 如需固定签名，按表格在仓库 **Actions Secrets** 中配置四项，妥善备份自己的私钥。
4. 修改 `appVersionName` 后推送匹配标签：`v0.1.0` 发布正式 Release，`v0.1.0-test.1`
   发布测试预览版（GitHub prerelease）。工作流会生成正式签名 APK；手动运行只保存构建产物。
   提交前须在 `CHANGELOG.md` 添加对应标签的非空版本说明；发布正文自动取自这一节。
5. 旧 debug 包与新正式签名不同，首次切换通常需要卸载旧包；本地设置可能随之删除。

GitHub-hosted execution can only be confirmed after uploading this repository and
running its workflows. Local verification does not claim that a hosted run occurred.
