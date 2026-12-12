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

## Gitee mirror and token

The signed tag workflow can mirror the exact files from `dist/release/` to
`https://gitee.com/wangxs12/mcarplay`: the APK, `SHA256SUMS.txt`,
`signing-certificate.txt` and bilingual changelog notes. The APK is built and signed
once; the workflow uploads those same bytes to both release hosts. The in-app updater
still checks SHA-256, package/version and the installed signing certificate before
offering the Android installer.

Create a Gitee personal access token with the **`projects` scope**, which permits release
and attachment operations for `wangxs12/mcarplay`. Add it to the GitHub repository under
**Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Meaning |
| --- | --- |
| `GITEE_TOKEN` | Gitee personal access token for the mirror repository |

The token is used only by the release workflow's Python publisher. It is not a Gradle
property, build input, source file or APK resource. The tagged workflow fails if this
secret is missing or Gitee cannot verify the mirror, so configure it before publishing.
Automatic app updates use anonymous Gitee API requests and fall back to GitHub when Gitee
has no usable release or its anonymous API is limited.

### Manual fallback

If the CI secret is unavailable, download the signed APK, `SHA256SUMS.txt` and
`signing-certificate.txt` from the GitHub release. Create or open the matching Gitee
release tag and upload those three files plus the same bilingual release notes. Do not
rebuild or re-sign the APK for the mirror. The helper can also publish a local
`dist/release/` directory after a signed build:

```bash
python tools/release_notes.py --tag v0.1.9-test.2 --output /tmp/mcarplay-release-notes.md
python tools/publish_gitee_release.py \
  --tag v0.1.9-test.2 \
  --commit "$(git rev-parse v0.1.9-test.2^{})" \
  --notes-file /tmp/mcarplay-release-notes.md \
  --artifact-dir dist/release
```

Set `GITEE_TOKEN` in the shell's environment through a secure prompt or secret manager
before running the helper; do not put its value in the command line or shell history.
The helper checks the APK checksum and certificate report, skips an existing same-name
attachment only after matching its downloaded SHA-256 and size, and verifies replacement
bytes before deleting stale attachments. Upload and cleanup retry three times, then fail.
It refuses to publish if the token appears in release notes or any release file.

The code repository mirror is a separate operation: configure Gitee's repository import
or pull mirror in the **GitHub → Gitee** direction. It does not build or sign Android APKs.
This release workflow is the only signed artifact publisher; no Gitee Go signing build is
used.

### Gitee 镜像与令牌

签名标签工作流可把 `dist/release/` 的同一批文件镜像到
`https://gitee.com/wangxs12/mcarplay`：APK、`SHA256SUMS.txt`、`signing-certificate.txt` 和双语
更新说明。APK 只构建、签名一次，工作流将相同字节上传到两个发行站点。应用内更新仍会在打开
Android 安装器前检查 SHA-256、包名/版本和当前签名证书。

在 Gitee 创建带 **`projects` scope** 的个人访问令牌，用于对 `wangxs12/mcarplay` 读取、创建/更新
Release 及上传附件，
然后在 GitHub 仓库 **Settings → Secrets and variables → Actions → New repository secret** 添加：

| Secret | 用途 |
| --- | --- |
| `GITEE_TOKEN` | 访问 Gitee 镜像仓库发行项的个人访问令牌 |

令牌只交给发行工作流中的 Python 发布脚本，不是 Gradle 属性、构建输入、源码或 APK 资源。
未配置密钥或 Gitee 镜像校验失败时，标签工作流会失败，因此发布前须配置该密钥。应用查询公开 Gitee API
时不使用令牌；若 Gitee 没有可用发行项或匿名 API 受限，自动频道会回退到 GitHub。

### 手动备用发布

如果暂时无法配置 CI 密钥，可从 GitHub Release 下载正式签名 APK、`SHA256SUMS.txt` 和
`signing-certificate.txt`，在 Gitee 创建或打开相同标签的 Release，再上传这三个文件及相同的双语说明。
镜像时不要重新构建或签名 APK。完成本地签名构建后，也可使用上面的 Python 帮助脚本发布 `dist/release/`。

运行前通过安全提示或密钥管理器把 `GITEE_TOKEN` 放入 shell 环境；不要把令牌写到命令行或 shell 历史。
脚本会核对 APK 校验值和证书报告；只有下载并比对 SHA-256 与大小后才跳过同名附件。替换时先上传并验证新文件，
再删除旧附件。上传和清理最多重试三次，耗尽后失败；发行说明或资产包含令牌也会拒绝发布。

代码仓库镜像与发行附件发布分开配置：如需同步源码，请配置 Gitee 从 **GitHub → Gitee** 拉取/导入，
不会构建或签名 Android APK。签名产物只由本 GitHub Actions 工作流构建和发布，不使用 Gitee Go 签名构建。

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
