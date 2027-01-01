# Connection Diagnostics

[English README](../README.md) | [中文说明](../README.zh-CN.md)

Standard builds and all release builds export redacted reports. The explicitly
disclosed `remote/debug` diagnostic export described below is unredacted.

## For users (standard/release)

1. Reproduce the problem, then tap **导出脱敏诊断报告** on the main connection card.
   No computer, root or Shizuku is required.
2. If the app disappeared, reopen and export immediately. Do not reinstall or
   clear app data first: recent previous-process evidence is included automatically.
3. Review the text, then choose **分享文件**. Files are in `Download/mcarplay/`.
   Nothing is automatically uploaded.
4. Include the report ID, local failure time, reproduction steps, receiver model
   and firmware, screen message, and whether video, audio and touch work.
   Do not include passwords, pairing material or location screenshots.

For CarWith entry-stage failures, allowing **Notification access** for mcarplay
lets the report show whether a CarWith notification was observed while the seven
ports were closed. This reuses the existing media/music permission; it records
only the fixed CarWith package presence, foreground-service flag and timing, not
notification titles or text. Without that access the claim stays explicitly
unknown instead of treating "no notification seen" as "CarWith never started".

The log switch controls display, not file diagnostics. Clearing the UI console
does not erase report history. Long-pressing the log export icon includes larger,
still-redacted recent runtime history.

## Contents and retention

- App version/code/flavor, APK SHA-256 and signing-certificate fingerprint identify
  a build even when multiple APKs display the same version.
- Phone/Android/ROM and CarWith/CarLife versions, entry availability, permissions,
  Bluetooth/WLAN and active/bound network transports. Environment fields describe
  export time, not necessarily the state when the problem occurred.
- `bluetooth.identitySource` records where the phone's Bluetooth address came from
  (`SHIZUKU`, `SETTINGS`, `MANUAL`, `REMEMBERED` or `NONE`). Redacted reports exclude
  the address; remote/debug also includes the stored identity in its raw snapshot.
- Random process/attempt IDs correlate stage transitions, warnings, terminal
  reasons, elapsed time, media counts and coarse memory/thread samples. Critical
  events use JSONL schema 1, independently of verbose protocol logs.
- `MILESTONE` events (with a `milestone` field) record the first time an attempt
  reaches each phone-side step: `BT_LINK`, `IAP2_IDENTIFIED`, `IAP2_AUTHENTICATED`,
  `WIFI_CREDENTIALS` (only a complete accessory-provided configuration, never a bare SSID),
  `WIFI_JOINED`, `CTRL_INVITED`, `RECEIVER_RESOLVED`,
  `AIRPLAY_CONNECTED`, `PAIR_SETUP`, `PAIR_VERIFY`, `AUTH_SETUP`, `SESSION_SETUP`,
  `RECORD`; `FIRST_CARWITH_VIDEO`, `FIRST_VIDEO` and `FIRST_AUDIO_PACKET` carry
  `CARWITH_FRAME`, `FIRST_VIDEO` and `FIRST_AUDIO`. Repeats are not journaled and
  details hold only fixed tokens (`source=0x5703`, `port=fallback`, `savedTrust=true`).
  `PAIR_SETUP` is absent when saved trust was reused. The layers are independent:
  `IAP2_AUTHENTICATED` records the phone sending `0xAA05`; it does not prove local
  certificate/signature verification or imply `PAIR_VERIFY`. `AUTH_SETUP` records
  HTTP 200 and the response shape; the current implementation does not verify MFi
  certificates/signatures and still proceeds to SETUP after auth-setup errors.
  Bluetooth milestones belong to the attempt that was current when
  they arrived, so an attempt that a receiver restart began at Wi-Fi may lack them.
- A saved pairing rejected during `pair-verify` records a `NOTE` using
  `PAIRING:HOMEKIT_PAIRING(reason)`. The reason is `identity_mismatch` for a changed
  identifier signed by the saved key, `signature_mismatch` when the saved key cannot
  verify the signature, or `authentication_rejected` for the TLV rejection. Recovery
  can also report `recovery_key_mismatch` if `pair-setup` returns a different verified
  public key. The notes stay attached to the attempt if Bluetooth later closes.
  A successful re-registration records `PAIR_SETUP` followed by `PAIR_VERIFY` with
  `savedTrust=false`.
- `AUTO_CONNECT` events cover the interval before a connection attempt exists.
  `ACL_TRIGGER` records accepted or duplicate Bluetooth wakeups, `FOREGROUND_SERVICE`
  records the background start request/result, `SESSION_START` links the request to
  the connection attempt, and `CANCEL` records fixed cancellation reasons such as a
  disabled switch, manual disconnect, superseded request, cooldown or breaker.
  `requestId` is process-local; once the session starts, `attempt` is the same ID used
  by the connection milestones. `timeMs` is wall time and `elapsedRealtimeMs` is the
  boot-relative monotonic clock; neither is an attempt-relative offset. These records
  omit Bluetooth addresses, SSIDs, credentials and raw exception text. They locate
  the sequence; they do not prove that the vehicle displayed the picture or played sound.
- After `EXPORT_SNAPSHOT` the report adds `STAGE_DURATIONS` (accumulated milliseconds
  per stage, `*` on the current one), `MILESTONES` (offset from the attempt start, or
  `none`) and, while waiting or after a failure, `BLOCKED_AT <STAGE>:<STEP>` naming the
  missing step (for example `PAIRING:HOMEKIT_PAIRING` after TCP connected but before
  pair-verify). Loss of the bound Wi-Fi during receiver discovery ends that attempt
  with `WIFI_LOST` and `BLOCKED_AT DISCOVERY:WIFI_LOST`. `WIFI_JOINED` stays in
  `MILESTONES` as a historical event. The card hides the last milestone on Wi-Fi
  loss so an earlier join cannot be mistaken for the current network state.
  With the optional car Wi-Fi discovery retry enabled, look for a **new attempt ID**
  after `WIFI_LOST`. Manual “Always car Wi-Fi” connections can retry once if Android
  restores the same verified access point on a new network within four seconds.
  A phone-data attempt can end in `WIFI_JOIN_FAILED` even when Android is already
  on the hotspot. Check whether the app obtained a separate local connection.
  The main card shows the same layers as a stepper. After 30 s from
  `BT_LINK` without `RECORD` it shows a generic receiver-reset hint. Only an exact
  `CHERY / Tiggo / 320.17.7` fingerprint shows the observed Chery Arrizo 8
  connection-window hint. That head unit measured 30.002 s from its own `TimerThread begin`, then
  stopped the failed attempt and deregistered Bonjour; a later success used a new
  upper-layer Start. Phone `BT_LINK` is only an approximate alignment point, and
  this hint neither stops the phone attempt nor promises an automatic retry.
  That window was observed only on that head unit. The report mapping and software /
  on-device checks are in [the Arrizo 8 regression matrix](ARRIZO8-PROTOCOL-REGRESSION.md).
- Source H.264 frames, video transport writes, native PCM chunks and sent audio
  packets are separate evidence. Writes do not prove receiver display or sound.
- `SCREEN_OUTPUT` events and the snapshot field `screenSuspended` distinguish an
  intentional main-screen pause from transport stalling. While the head unit owns
  the screen, the report states that video is suspended instead of warning that no
  new frame was written. The state clears only after the first fresh IDR is sent;
  the screen stream socket, audio and keepAlive remain active.
- Audio teardown attribution keeps the measured interval after audio start. Durations
  below 10 s are written in milliseconds rather than rounded to `0s`, and a teardown is
  called the observed ~10 s link-watchdog shape only within an 8–12 s window; shorter
  and longer intervals keep their own label (issue #55, owner report; not yet retested
  in that car). A 16–559 ms teardown after the audio SETUP is reported as a short
  post-audio teardown, not as an incompatible audio profile.
- `RECEIVER_DETECTION` and `DETECT` notes contain the local wizard's fixed state,
  trial/stage, storage status and media/input counters. Private receiver bindings,
  installation secrets and environment/capability digests are excluded. Counts do
  not replace the user's picture, sound or input confirmation. See
  [receiver detection](RECEIVER-AUTODETECT.md).
- `BLUETOOTH_DIAGNOSTICS` is an in-process, per-attempt Bluetooth snapshot. `BT-DIAG`
  runtime lines record local iAP2/CarPlay SDP registration and listener state,
  observed bond/ACL changes, SDP query completion/timeout/not-started/error,
  RFCOMM socket creation versus connection failures and elapsed time, cancellations,
  incoming iAP2 target decisions, and capability-port connections. Peer numbers
  are local to a run; no names or addresses are included. Repeated identical
  outbound failures for the same peer are logged at most once per 15 s; every attempt is counted.
  The fixed summary omits exception text: only allowlisted exception classes,
  fixed reasons, `readRet`, numeric socket status, and known errno tokens survive. `READ_FAILED` does not
  distinguish a closed socket from a timeout when Android reports both possibilities.
  Local registration is **not** evidence that the head unit saw the SDP records;
  capability-port connections are not iAP2 handshakes, and a zero count does not
  prove that the head unit never queried SDP. Snapshots end with the process;
  recent `BT-DIAG` lines remain in the existing bounded runtime history.
  Only remote/debug additionally records original exception stacks and exact
  peer addresses in `REMOTE-RAW` lines.
- L7 opt-in Bluetooth enhancements add `BT-BLE`, `BT-COEX`, `BT-CDM`, `BT-POLICY`,
  `BT-ROOT` and `BT-ROOT-DIAG` runtime lines. They record fixed state names,
  counts, bounded timeouts, recovery outcomes and sanitized policy values; peer
  names/addresses and the raw `dumpsys bluetooth_manager` output are not logged.
  Root diagnostic summaries pass through `DiagnosticRedactor` before either the
  UI or runtime log. Persistent restore/peer markers live only in app-private
  preferences (`bt_root_restore`, `bt_policy_restore`, `bt_peer_quirks`) and are
  not copied into support reports. All L7 feature groups remain default-off and
  their absence must not be read as a connection failure.
- `CARLIFE_SELF_TEST_DIAGNOSTICS` retains the current or last standalone source
  self-test snapshot in this process: entry request result and route (`ATTACHED`,
  `CARWITH_ENTRY`, `LEGACY_ROOT_SERVICE`, `CARWITH_SETTINGS`, or `NONE`), whether it began in
  the background, protocol state, elapsed time, parsed video counts, and the
  existing seven-channel connection attempt's progress. `pendingPort` is the
  current connect, `lastFailedPort` the last observed failure, and
  `openedThisAttempt` the ports opened in that attempt, possibly already rolled
  back. `allConnectedOnce` is historical, not a claim that sockets remain open.
  `CARLIFE-DIAG` lines carry a source-run ID and record entry, source environment,
  all-listeners-connected, stop and failure snapshots. No extra TCP probes are
  made: a second connection can reset CarLife's session. With the default-off
  `compat_carwith_entry_retry` experiment enabled, when the seven listeners are
  not ready, a compatible entry request is not issued while the phone is
  locked or in Doze: the summary sets `entryDeferred=true`, `event=ENTRY_DEFERRED
  reason=LOCKED_OR_DOZE` records only fixed interactive/keyguard/idle flags, and
  unlock or Doze exit releases it from background work with `event=ENTRY_RETRY
  reason=POWER_READY`. The runtime log line `CARLIFE: 手机处于锁屏/Doze，暂不请求
  CarWith 入口` has the same meaning. A wake event never launches CarWith on the
  broadcast thread; a deferred request is released once, and a post-lock retry is
  throttled to 3 s (a ready transition inside the throttle schedules one delayed
  background retry even if no later broadcast arrives) and capped at two
  ready-state requests per session. Connecting seven ports clears a still-pending
  deferral, cancels any scheduled retry and prevents later lock/unlock events from
  relaunching CarWith; an ordinary retry already decided by a wake/timer rechecks
  `portsConnected` under the same lock before launching, while an attached no-video
  fallback that deferred once under lock/Doze is still released once after unlock or
  Doze exit and clears `entryDeferred` when claimed. If the wake receiver cannot be
  registered, `event=ENTRY_WAKE_UNAVAILABLE reason=REGISTER_FAILED` is recorded and
  the old one-shot request path runs without the lock/Doze deferral. Video arrival
  clears a still-deferred attached fallback and the launcher rechecks the frame count
  before acting, so an unlock after video started does not open the entry. With the
  experiment off (the default) none of these deferral lines appear: the first 7240
  failure requests the entry once immediately, no power receiver is registered,
  `entryDeferred` stays false and the summary keeps its old fields. A timeout while
  the entry is still deferred ends as `CARWITH_ENTRY_DEFERRED`, never as
  `CARWITH_ENTRY_BLOCKED`. With the experiment on, only the explicit manual `USER_STOP`
  disconnect path marks an in-flight background entry as suspicious: its STOP summary has
  `failed=false`, `entryBlockedSuspected=true` and `code=CARWITH_ENTRY_BLOCKED`
  (while `entryDeferred=true` is retained when no request was issued). An automatic
  listener timeout instead emits `event=FAILED` and then a STOP summary with
  `failed=true` and `code=CARWITH_ENTRY_BLOCKED`; the logbot early-stop rule matches
  only `failed=false` STOP summaries, so it does not duplicate or mislabel the
  timeout classification. Automatic teardown and video-end stops do not set
  `entryBlockedSuspected`. These records locate the phone-state deferral; they do
  not claim that CarWith received the entry or that a vehicle displayed video.
- `CARWITH_NOTIFICATION_PROBE` is a process-wide, read-only presence probe that
  reuses the existing notification-access grant. It records only whether a
  notification from `com.miui.carlink` was observed, whether
  `FLAG_FOREGROUND_SERVICE` was set, active counts, removals and elapsed
  timestamps. Notification keys, titles, text, progress and other content never
  enter the report or runtime log. `access=CONNECTED` means the listener is
  actually bound; `UNKNOWN` or `DISCONNECTED` cannot support a claim about
  whether CarWith started. In a CarLife attempt, `baseline=run` and
  `deltaPosts`/`deltaForegroundPosts` compare against the session start.
  `notification.accessEnabled` is the export-time settings-list value, not proof
  that the listener was bound or that a notification was delivered.
  `CARLIFE_SELF_TEST_DIAGNOSTICS` also carries the same probe snapshot with
  `commandFrames`; zero command frames after all seven ports connected is
  evidence of a silent protocol channel, not of a working cast session.
- Source environment fields describe the fixed CarWith/CarLife packages' enabled
  and system-app flags, declared/granted permissions, the CarLife connect-service
  declaration and caller permission, and the readable CarWith global feature
  switch. Export environment fields are still export-time observations; runtime
  `CARLIFE-DIAG event=ENV` records a source-start sample. Missing privileges are
  observations, not a diagnosis. Private consent preferences and actual other-app
  activity/process execution cannot be verified by these fields. `entry=REQUESTED`
  means the local `startActivity()` returned, not that CarWith received it.
- `videoSource` and `permission.READ_PHONE_STATE` record the selected display
  source and permission grant at export, not SIM or subscriber data. The
  `VIDEO_SOURCE` timeline note identifies the source used for the session.
  A dashboard display startup failure closes the attempt as `SETUP_FAILED`
  with a local display-start detail.
- `POWER` notes record screen-off, screen-on, unlock and Doze transitions while
  streaming: interactive, keyguard locked/secure, Doze and battery-optimization
  exemption flags only. `STREAM_END_SCREEN_OFF afterScreenOffMs=…` marks a stream
  that ended while the screen was off. They locate lock-screen exits; they do not
  change any system state. `POWER: 实验策略生效——息屏不持 CPU 唤醒锁…` marks the
  default-off experimental switch `compat_no_session_wake_lock`: the foreground service and
  Wi‑Fi streaming lock stay, but `CarPlayService` skips its session
  `CarPlaySender:session` CPU wake lock; when the switch is off the established wake-lock
  baseline remains. The screen-off hint names HyperOS `MiResMonitor:wakelock` and points at
  the switch because long-held background CPU wake locks can be killed by that resource
  monitor even with battery-optimization exemption (issue #301).
- Streaming runtime-log lines (numbers and codec parameters only):
  - `VIDEO: CarWith 参数集` and the phone encoder's `参数集` lines: SPS/PPS traits (profile, constraint flags, level, POC
    type, reference frames, VUI timing and reorder depth, CABAC, 8×8 transform) plus the avcC and config-header bytes;
  - `VIDEO: 透传码流统计` and `VIDEO: 转码统计`, written after 300 frames, then every 30 s, on a switch to transcoding
    and at stream end: slice/NAL composition, frame sizes, IDR intervals, send gaps, slow socket writes, queue drops,
    the time from the last sent IDR to each receiver `forceKeyFrame`, and how fast CarWith answers a key-frame request;
  - `VIDEO: 视频输出停滞` / `视频输出恢复` / `自动补救已用尽` from the output-health watchdog (issue #72 task C). The
    one-line diagnosis names the class it can prove: `写阻塞` (a `write`/`flush` has not returned, or the source already
    produced another frame), `编码器无输出` (input is flowing but the encoder produced no new frame), or `无输入`
    (CarWith itself has no new frame; **not** an encoder fault). Only `编码器无输出` triggers bounded key-frame
    requests (at most 3 rounds, ~5 s apart). A blocked write never does: a new IDR would queue behind the stuck write.
    At ~20 s the watchdog stops auto-remediation, logs `自动补救已用尽`, keeps the transport open and leaves the peer
    death decision to `TcpLiveness`. Main-screen pauses, orderly shutdown and session stop reset the watchdog without
    warning. These lines contain counts and classifications only.
  - `VIDEO: 透传队列已满` when the 8-frame passthrough backlog overflows: current depth, whether the dropped frame was
    a key frame, whether the path was passthrough or transcoding and the last socket write duration (to tell a slow
    receiver/link from a slow local pipeline; both the passthrough and the encoded/transcoded write paths update it).
    A newer IDR replaces the queued stale frames so it becomes the only recovery point, and the decoder-discontinuity
    flag travels atomically with the first frame queued after a drop. Overflow also asks CarWith for a key frame, at
    most once per second, off the CarLife reader thread;
  - `VIDEO: 车机经屏幕数据口回传` / `车机关闭了屏幕数据口` when the receiver writes to or closes the video data port;
  - `TIMING:` drift of the receiver's clock against the phone's monotonic clock, and the timesync request interval;
  - `AIRPLAY: /info 显示表面` shows the receiver's `displays[0]` pixel size, the initial UI region when `viewAreas`
    is declared, and advertised `displayPanels` geometry. It flags a difference of at least 10% between the pixel
    and physical aspect ratios. The line represents display identifiers with aliases;
  - `CARLIFE: 将声明 DISABLE_RESOLUTION_OPTION=1，请求 CarWith 按车机显示尺寸` records the negotiated source
    request and AirPlay target size. The first `CARLIFE: 实际视频尺寸` reports the source SPS size.
    `DISPLAY: 物理比例布局候选` gives the inferred size for diagnosis. `DISPLAY: 物理比例布局已启用` records a
    verified physical profile; the registered Chery layout is reported by the `CARLIFE:` line without this marker.
    `DISPLAY: 物理比例布局回退` records the new CarWith size request after transcode startup fails;
  - `EVENT: 首次收到车机命令` (the structure of each new command type, never its values), `EVENT: 本轮车机命令统计`,
    non-200 event replies, the `modesChanged` reply shape and the full `/info modes`;
  - `EVENT: 触摸坐标范围 minX..maxX × minY..maxY` on the first mapped touch, showing whether the HID descriptor's
    logical range or the `/info displays[0]` fallback is in use; followed by the existing throttled raw touch lines;
  - `SESSION: 本轮车机交互统计` (forceKeyFrame / requestUI / touch counts) and `CARLIFE: 入流门控` rejoin lines;
  - `AUTO:` manual-disconnect cooldown skips, including already queued service and controller starts. The 30 s cooldown is
    scoped to the selected receiver; a manual connection overrides it. A new connection waits for the previous teardown;
  - `PAIRING: stage=SETUP/VERIFY reuse=…` distinguishes registration from verification with a saved receiver identity.
    Only an explicit TLV authentication rejection invalidates saved trust; EOF, HTTP 403 and busy errors do not. Private
    receiver identity records remain in app preferences and are not added to the support report;
  - `AIRPLAY: TEARDOWN` records separate screen-stream and full-session responses before Bluetooth/Wi-Fi cleanup.
    `SCREEN:` logs a screen-only SETUP/RECORD after a mid-session screen relinquishment and a later `requestUI`.
    A 200 reply or fresh video writes do not prove that the receiver returned to CarPlay; check touch counts and user feedback;
  - `AIRPLAY-LIVENESS:` reports `TCP_CONTROL`, `RTSP_FEEDBACK`, `MEDIA_STREAM` and `UDP_KEEPALIVE` separately.
    `PROBE_DUE` and `STALLED` are observations, not proof that the receiver closed the session. A TCP EOF or reset is
    reported immediately as `CONFIRMED_DISCONNECTED reason=peer_closed`; local close is `client_closed`. Orderly stop
    remains `stopping=true` until the local socket closes. RTSP `/feedback` waits one second after a successful response
    before its next request (request latency adds to the start-to-start interval); silence is `PROBE_DUE` at 2,017 ms,
    `STALLED` at 10 s, and emits repeat stall notices every 180 s while it remains silent. UDP keepAlive sends a 4-byte
    datagram every 2 s and has no reply; its 4 s probe and 10 s stalled states are advisory and cannot confirm disconnect.
    The monitor only observes local send success or error, so a successful UDP `send()` does not prove receiver delivery.
    An intentional media pause makes `MEDIA_STREAM` idle; it does not suppress an independent RTSP or TCP failure.
    L1 virtual-clock tests cover 1 s feedback events, thresholds and channel priority in `AirPlayLivenessMonitorTest`;
    L2 loopback replays verify recurring feedback requests and cover withheld feedback, EOF/reset, silent UDP and media
    pause in `AirPlayLivenessReplayTest`. These synthetic replays do not establish behavior on a physical receiver. Any
    future change to disconnection or keepAlive policy needs its own behavior-only slice and receiver evidence;
  - `ENV:` at the first frame and every 60 s: Wi-Fi RSSI, frequency, standard and link speeds, estimated
    bandwidth, thermal status, interactive, power-save and battery level. SSID and BSSID are not recorded.
- Uncaught stacks and up to five exit records from this app only; an available
  recent crash/ANR trace is capped at 64KB. Other apps' logcat is not read.
- Default redacted runtime tail: 512KB; remote/debug export tail: up to 4MB.
  Journal: two 128KB segments; runtime storage: two
  approximately 2MB segments. Truncation is marked. History is bounded, not
  permanent; clearing app data removes it.

Redacted exports remove common credentials, key fields, wire dumps, contact/location fields
and URLs. MAC/IP addresses and known receiver/network names use report-local
aliases. Details redacted before journal storage use generic placeholders, not
cross-event identities. APK/signing fingerprints are deliberately retained.
Arbitrary free text cannot be guaranteed anonymous: review before sharing.

### Wi-Fi credential identity experiment (C2-3)

The `compat_credential_identity` compatibility preference (default **off**) enables a
same-SSID network identity experiment. When off, the existing SSID-only/KNOWN_SSID
handoff and the single-entry target+SSID credential cache are unchanged. When on, the
cache also stores an in-memory identity built from the stable receiver binding, the exact
SSID, the iAP2 security type, the channel (when known), a credential digest and, when a
complete endpoint provides one, a device/public-key fingerprint. A complete 0x5703/0x4301
configuration for the same binding and SSID with different known fields replaces the old
entry and records only fixed change tokens (`BINDING`, `SSID`, `SECURITY`, `CHANNEL`,
`CREDENTIAL`, `ENDPOINT`).

The credential and endpoint digests are HMAC-SHA256 over length-prefixed fields with a
fixed domain separator and a random 32-byte salt generated once per app process. The salt
and digests are never persisted, logged or exported. Digest comparisons use constant-time
equality. A KNOWN_SSID-only endpoint therefore cannot prove a password rotation by itself;
the experiment only rejects cached credentials when a known endpoint/identity field
conflicts. It does not invent a password, an open network or a security type.

When the experiment is on and Shizuku is available, `cmd wifi list-networks` snapshots
before and after an App `connect-network` command identify newly created netIds. A netId
is registered only when the command succeeded, the same SSID was absent before, exactly
one new matching netId appeared after, every new security row matches the current target,
and the receiver binding is known. Multiple new rows, an existing user-saved same-SSID
network, incomplete reads, unknown/different bindings and failed commands never create
ownership. A same-SSID row present before the command is treated as user-owned or an
in-place edit, so its ownership is dropped rather than updated; a changed system security
string for a registered netId also drops ownership without deleting it. `cmd wifi
list-networks` exposes only netId, SSID and security, so a password-only edit of the same
SSID/security row cannot be distinguished; L3 must verify that boundary. The rejoin proof
uses Network value equality (netId), so a same-netId in-place reconnect is conservatively
rejected and falls back to user confirmation; this cost is intentional and must be checked
on real hardware. Before the next
join for the same SSID and binding, a different identity
forgets only registered netIds; a user-saved same-SSID network is never removed
automatically. At session end the same process-lifetime registry can forget only its own
deep-fallback-created netIds; silent/legacy join configurations remain because saving them
is their intended behavior. The registry is not persisted: after a process restart, or once the configuration
is gone, ownership is unknown and no network is removed. An App-created network can
therefore remain after a restart until the user removes it or a later in-process identity
rotation handles it; this is the deliberate safe residual boundary. Without Shizuku, list/forget is skipped and the
cache/manual-join hints still work. The ownership registry ends with the process, so a
restart cleanly falls back to "do not delete". The legacy deep-fallback SSID cleanup is
not armed in this mode.

Diagnostics may mention that an identity changed, but not the binding, SSID, digest,
fingerprint, netId, passphrase or raw key material. New identity logs use fixed phrases
and do not append the raw SSID. If such a field ever reaches a log, `DiagnosticRedactor`
treats `networkIdentity`, `credentialDigest`, `credentialFingerprint`, `identityKey`,
`endpointFingerprint`, `targetBinding`, `wifiBinding`, `ownedNetwork`, `netId` (including
comma-separated lists), `device`, `deviceIdentifier` and endpoint UUID keys as secrets.
A `uuid=` value is redacted only on an endpoint-identity line (one that also carries
`device`, `deviceIdentifier`, `publicKey` or `endpointFingerprint`), so HID/SDP service
UUIDs remain visible as protocol noise. APK/signing fingerprints are retained.

Channel identity accepts the iAP2/CarPlay range 1..233, including 6 GHz channels above
196. The live probe maps 5955..7115 MHz to those channels; a channel that cannot be mapped
stays unknown and never causes a deletion. iAP2 security type 3 is WPA3 Transition: the
silent command uses the AOSP `wpa2` keyword because a transition AP accepts WPA2-PSK,
while live identity accepts both PSK and SAE association for target 3. A secure network
with an empty passphrase returns no command and is downgraded to the existing
KNOWN_SSID/manual path instead of being synthesized as `open`.

When the experiment is off, SessionController does not compute or pass endpointChanged,
endpointFingerprint or the post-bind endpoint callback; the cache stores/comparses no
last-bound endpoint history, so the legacy lookup, policy inputs and SSID cleanup remain
byte-for-byte equivalent. When on, the handoff/accessory path records the last successfully
bound endpoint fingerprint from the endpoint device identifier/public key. A same-binding, same-SSID, same-security/channel,
same-credential endpoint with a different fingerprint is treated as a different receiver
identity and must rejoin or ask; silent/specifier bound shortcuts also re-check the same
last-bound identity. The endpoint fingerprint and the credential digest are salted
per-process values and are never persisted or logged.

When there is no binding history (fresh process or first connection), the experiment does
not silently bind a same-named live network based only on SSID. It can ask the user to
confirm the current network or rejoin/limited-bind through the normal safe path, but it must
not implicitly mix another receiver's network. Toggling `compat_credential_identity` at
runtime clears both the legacy and identified cache representations on the next cache
access, so a stale entry from the other mode is never reused; a deep-fallback network whose
old SSID-level cleanup was armed before the switch is intentionally left to the owned-netId
path/restart boundary. The documented rollback still prefers a restart.

Rollback: turn `compat_credential_identity` off (or call
`CompatibilityPrefs.setCredentialIdentity(context, false)`) and restart the app. The legacy
handoff path returns, and the in-memory identities, ownership registry and digests from
the experiment are dropped. Existing JVM replay and virtual-receiver coverage does not
establish a real vehicle or receiver result; L3 same-SSID rotation, receiver-binding switch,
cancellation during list/forget/probe, reconnect/process restart, WPA3 Transition/SAE,
no-Shizuku, user-saved same-SSID preservation and probe TOCTOU testing is still required
before any default-on decision.

### Unredacted remote/debug export

`DiagnosticExportPolicy` permits raw exports only when flavor is exactly `remote`,
build type is exactly `debug`, and the debug flag is true. Even a debuggable
release build remains redacted. There is no preference or server command that enables
raw export in standard or release. The raw path skips report redaction for runtime
logs, timeline detail, summaries and this app's exit records. Newly recorded
remote/debug timeline details and exception stacks retain their original text;
text already discarded at the source by an older version cannot be recovered.

Raw reports have `privacyMode=UNREDACTED_REMOTE_DEBUG` and `-raw.txt` filenames.
They can contain names, MAC/IP addresses, hotspot details and passwords or pairing/
session data already present in retained logs or wire dumps. The debug setup
screen and update-resume prompt disclose the scope; an export notice precedes
writing the file. The exported file is shared manually. An enabled, configured
remote bridge continues to stream runtime logs under its existing behavior.
The external agent log API still applies its existing redactor and is not a
new raw-download or command endpoint. Its browser viewer (`/log-viewer/`) holds
no data: it needs the same read-only bearer token, keeps it only in the tab's
session storage, and its whole-file export (`/api/v1/export`, up to 64 MB) is
redacted server-side with one redactor so `<NAME-n>` aliases agree across lines.
Paged views redact each response separately, so aliases can differ between pages.
`tools/debug-bridge/local-viewer.mjs` serves the same page on this machine only
(`127.0.0.1`) and forwards the caller's token to the bridge; it stores no token.
Against a bridge without `/api/v1/export` it rebuilds the file from pages and
marks the download `X-Export-Mode: paged`, since aliases may then differ by page.

Additional `raw.*` export fields are supplied by the remote source set on the
background export thread: build fingerprint/ABI, stored phone/target Bluetooth
identity, paired-device cached classes/UUIDs, current WLAN identifiers and link
state, network handles/addresses/DNS/routes/interfaces, the fixed app/CarWith/
CarLife packages' version/UID/path/signing certificates/permissions/services,
component enabled settings, and this process's thread stacks. The collector
checks the same remote/debug guard before reading. It neither queries all
installed apps nor reads another app's private storage or system logcat.
Ordinary Android permission restrictions and privacy placeholders still apply.
No new permission request, active SDP/port probe, or shell command is added.

Collection remains bounded: up to 64 paired devices, 32 networks/interfaces,
96 services per selected package and 96 threads with up to 24 frames each.
Individual raw fields are capped at 64,000 characters and marked with
`raw.<field>.truncated=true` when capped. Original exception records are capped
at 24,000 characters; the existing rotating log and journal budgets still apply.

### Bluetooth capture analysis (`BTSNOOP`)

Apps cannot enable or read the Bluetooth HCI snoop log, so the main screen's
"Bluetooth capture analysis" page (`diagnostics/btsnoop/`) analyzes a bug report
instead. The user sets the HCI log to *Enabled* (on Android 13 the GD stack treats
*Filtered* as off), restarts Bluetooth, reproduces, takes a bug report and shares it
to mcarplay (`ACTION_SEND_MULTIPLE`, `application/vnd.android.bugreport`) or picks the
zip or a raw `btsnoop_hci.log`. The page streams `FS/data/misc/bluetooth/logs/btsnoop_hci.log*`
out of the zip (one nested zip level) without copying, storing or uploading it.

Each analyzed file appends `BTSNOOP:` lines to the debug log, so later exports include them:

- local class of device, local name length, counts of Write EIR commands containing
  CarPlay `2d8d2466` or LE CarPlay UUID `0xFC94`, the last command's UUIDs and list
  completeness, and CarPlay UUID presence in the EIR commands around Inquiry Scan enable and disable commands;
- per peer, numbered by first appearance: class of device, ACL connections by initiator,
  Simple Pairing results and L2CAP connections by PSM;
- each SDP query in both directions: PDU, search pattern, byte limit, responses,
  continuation requests, status (`完成`, `请求方中止续传`, error, unanswered, open at end),
  attribute bytes and records by service class, with index, byte offset and RFCOMM
  channel for CarPlay, iAP2 and WiAP records. PnP replies can include `VendorIDSource` and `VendorID`
  when the reply identifies its service class or the query targets PnP, including a handle returned
  by a PnP search on the same SDP channel. The report keeps decodable records from earlier fragments
  when a continuation ends in an error.

The summary reports host-side HCI commands and SDP traffic. Correlate them with the receiver's
recognition result and RFCOMM callback. `0xFC94` in a Classic EIR command describes that command's
UUID list. Addresses, device names, service names, custom capture names, link keys and raw packets are omitted.

## Maintainer workflow

```bash
python3 tools/analyze_diagnostics.py /path/to/mcarplay-log-...-diagnostics.txt
python3 tools/analyze_diagnostics.py --align-end report-1.txt report-2.txt report-3.txt
```

The offline tool summarizes the last five retained attempts per report. Passing `--align-end` (or multiple report files)
additionally computes `T_end - T_anchor` across all non-benign ended `carplay` attempts and ranks milestones and stages by
lowest variance (`stddevMs`, `spreadMs`), helping locate candidate hidden receiver watchdogs; pass `--include-benign` to
include `USER_STOP`/`SUPERSEDED`/`NONE`/`ENDPOINT_PENDING`. `python3 tools/compare_diagnostics.py baseline.txt candidate.txt`
compares two reports of the same scenario (timeline order and normalised log lines per tag) and exits non-zero on a difference;
see `docs/ARCHITECTURE-REFACTOR.md` section 6. The QQ bot in
[`tools/logbot/`](../tools/logbot/README.md) builds a user-facing diagnosis on top of it;
update its `rules.py` when adding a `DiagnosticCode`. Its network-timeout rule excludes
`BT-DIAG` lines so RFCOMM dial timeouts do not produce hotspot advice. Correlate `process`,
`attempt`, `stage`, `elapsedMs`, `code` and counters with logs and user observations.
`track` separates CarPlay attempts (`carplay`) from CarWith self-tests (`self_test`);
the two never supersede each other. Showing a permission dialog is not recorded;
only a denial is.

### Remote connection/source diagnostic APK

```bash
./gradlew -Pmcarplay.diagnosticsBuild=true :app:assembleRemoteDebug
```

This produces `app/build/outputs/apk/remote/debug/app-remote-debug.apk`, package
`com.mcarplay.app.rd`, version `0.1.3-rd-diag3-debug`. It can update the existing
remote debug app when signed with the same debug key. Bridge settings and phone
identity stay in that app's storage; it does not update the standard app.
Stop the standard app before a controlled test. Start the diagnostic app, select
the target, start the connection, then select the phone in the head unit's Bluetooth
list. After about a minute, export the report and note whether the head unit
labels the phone as supporting wireless CarPlay.

For a standalone source failure, stop CarPlay and other CarLife sessions, keep
the phone unlocked and mcarplay in front, then run **CarWith 出流自检** for about
30 s and export. This does not require a head unit. The snapshot distinguishes
which of the seven ports is still pending from handshake/first-frame failures.
The older `-Pmcarplay.btDiagnosticsBuild=true` flag remains an alias for this
diagnostic build; it no longer produces the earlier `btdiag1` version.

The existing bridge log stream and support export both include the diagnostics.
The bridge command whitelist also accepts read-only `get_bluetooth_diagnostics`
for the current snapshot, including a still-pending RFCOMM connect. The bridge
also accepts `get_carlife_diagnostics` to read the current/last source self-test
snapshot without starting or stopping it. The external agent log API remains
read-only and does not expose command execution. No new
permissions, arbitrary shell, automatic support-report upload, or connection
fallbacks are added. An APK build and JVM checks do not establish Android 13 or
vehicle compatibility; the affected user's phone/head unit must still be retested.

| Code | Next check |
| --- | --- |
| `BT_PERMISSION`, `BT_DISABLED` | Bluetooth permission denied, or Bluetooth switched off. |
| `WIFI_PERMISSION` | Android 13+ nearby-WLAN-devices permission denied, or the optional precise-location path needed for persistent-MAC suggestion SSID verification is unavailable. |
| `LOCATION_REQUIRED` | Android 12 WLAN permission/location-service prerequisite. |
| `ENDPOINT_PENDING` | Awaiting receiver information; not a terminal failure. |
| `BT_LINK_CLOSED` | Control link ended before session establishment. |
| `WIFI_JOIN_FAILED`, `WIFI_LOST` | WLAN, nearby-device permission, system join confirmation and hotspot. |
| `AIRPLAY_CONNECT_FAILED` | AirPlay TCP endpoint was not reached; this is not a pairing-authentication verdict. |
| `PAIRING_FAILED` | AirPlay pairing responses and receiver state. |
| `SETUP_FAILED` | SETUP status and advertised capabilities. |
| `CARWITH_FAILED` | Component versions, entry, original permissions, handshake and source video. |
| `CARWITH_ENTRY_BLOCKED` | CarWith's seven listeners never appeared and the entry was requested while mcarplay was not in the foreground. Android/MIUI can drop such a background activity start without an error; on Xiaomi allow "Display pop-up windows while running in the background" (后台弹出界面) or keep mcarplay in front, then reconnect. When the Xiaomi permission is denied, mcarplay offers a shortcut to it before connecting. |
| `CARWITH_ENTRY_DEFERRED` | Only with `compat_carwith_entry_retry` enabled. The phone was locked or in Doze while the seven ports were not ready, so no CarWith entry request was issued during the wait; the listener wait timed out before unlock/Doze exit. Unlock the phone, leave Doze, and retry/reconnect. This is distinct from a background launch being intercepted. |
| `CARWITH_ENTRY_NOT_OBSERVED` | The notification listener was bound, no CarWith notification was observed during the wait, and the seven ports stayed closed. This is not proof that CarWith's code never ran, but it points to entry/activation rather than the later protocol. Keep mcarplay in front and start Baidu CarLife wireless connection from CarWith settings. |
| `CARWITH_ENTRY_STATUS_UNKNOWN` | The seven ports stayed closed and no notification listener was bound. The report cannot decide whether the CarWith entry ran. Use the CarWith settings entry manually; allowing notification access improves only future diagnostics. |
| `CARWITH_LISTENERS_PENDING` | A CarWith notification was observed, but the seven ports stayed closed. CarWith reached at least its notification/service phase; check the CarWith and Xiaomi CarLife versions and restart the factory wireless connection. |
| `CARWITH_PROTOCOL_SILENT` | All seven ports connected but the command channel delivered no CarLife frames. Listening sockets are not a valid cast session. Stop the existing CarWith connection and restart Baidu CarLife wireless connection from CarWith settings. |
| `CARWITH_BUSY` | Stop the standalone self-test before starting a formal CarPlay connection. |
| `VIDEO_CLOSED` | Transport ended. Status `stopped` after frames were sent (normal end, e.g. receiver off); `failed` if none were sent. Reset/broken pipe alone does not establish receiver crash. |
| `AUDIO_UNAVAILABLE` | Audio setup failed; video may continue. Inspect format and input/output counts. |
| `UNCAUGHT_EXCEPTION` | Captured stack; worker exception does not necessarily mean process death. |
| `USER_STOP`, `SUPERSEDED` | Expected user stop or replacement, not a connection defect. |
| `CONNECTION_INCOMPLETE` | Ended before pairing with no more specific cause; an `EXCEPTION` note carries any stack. |
| `DETECTION_TIMEOUT` | Explicit receiver detection reached its eight-minute pre-video budget; unobserved capabilities remain unverified. |

A missing END may mean an active session, abrupt termination or truncated records.
No exit records does not prove no previous exit. Do not attribute an old low-memory
record to a later reset without matching timestamps and receiver-side evidence.
Local car Wi-Fi without Internet validation is not by itself a connection failure.
At the first transmitted video frame, `NETWORK: default-route transport=… validated=… preference=… matches=…`
samples Android's default Internet route independently of the projection binding.
It contains no SSID, BSSID, IP or device ID. `matches=unknown` means the default
route cannot be confidently identified (for example redacted Wi-Fi identity or a VPN).
Validation may change after this snapshot; the connected homepage refreshes advisory notices
while visible. In phone mode, `NETWORK: phone-private-join-failed systemOnCar=true`
means the private join failed and the system was observed on the car hotspot;
`NETWORK: phone-private-join-failed systemOnCar=unknown systemWifiPresent=true`
means the private join failed while another system Wi-Fi network was present whose
SSID could not be confirmed (for example without location permission); neither
establishes that the system connection caused the failure. In phone mode the app
never adopts a saved same-name hotspot as its Internet connection and never forgets
saved Wi-Fi on its own. When phone mode is active while the car hotspot is still
Android's default route (normally because that hotspot is saved in system WLAN), the
connected homepage explains the cause and offers an **Open WLAN settings** entry so
the user can forget the hotspot or switch modes; it logs
`NETWORK: 手机流量优先但系统仍用车机热点上网——系统 WLAN 里保存了该热点…` (recognized by the
`phone_car_default` logbot rule). At the end of each phone-mode session the app also
removes the persistent-MAC `WifiNetworkSuggestion` entries it submitted for the car
hotspot, and removes `cmd wifi connect-network` configurations it created at a netId
it registered from a pre-command `list-networks` difference — user-saved networks and
configurations that existed before the command are left alone. Car-mode sessions keep
their saved hotspot for automatic rejoin.

**Wireless socket lease experiment.** The `compat_socket_lease` switch defaults to off. Turn it off
and reconnect to restore the original socket path. The current attempt keeps its setting. No lease
or lease messages are created when off, on USB or with an empty endpoint SSID.
The lease covers timing, audio data/sync and keepalive UDP. Stage C (#350) added TCP identity probes,
new control connections, events and the separate `/info` probe. Stage D (#351) added the initial
and replacement screen TCP streams. Both stages have merged. [Stage E](SOCKET-LEASE.md) is a local
candidate for clearer settings and report interpretation. Device validation and approval to change
the default or remove the switch are pending.

Read the following observations alongside the corresponding attempt's timeline and terminal code.
None establishes the session outcome or proves traffic interception.

- `NETWORK: socket lease active vpn=<true|false>` appears at most once per lease, after a successful
  provider operation. It says nothing about subsequent sockets or whether a connection succeeded.
  Only `NETWORK: socket lease active vpn=true` triggers `socket_lease_vpn_active`.
- `NETWORK: socket lease bind_failed kind=<tcp|udp> reason=<eperm|security|network_unreachable|socket|other> vpn=<true|false>`
  triggers `socket_lease_bind_failed`. The lease logs each reason at most once, across both kinds.
  A provider lookup or binding failure falls back to the original path for that socket. A missing
  deferred handle can be retried. It also yields `network_unreachable` if the VPN probe was positive,
  even without a call to bind. The `vpn` field is sampled when logging.
- `NETWORK: socket lease skipped reason=network_mismatch` triggers the informational
  `socket_lease_network_mismatch` rule. The verified and claimed networks disagreed, or the candidate
  guard observed a different or lost binding. The lease records this once and stops explicit binding
  for subsequent new TCP and UDP sockets in that attempt. Existing connections stay with their owners.
  This line alone says nothing about VPN status or a failed bind.

The VPN probe checks `TRANSPORT_VPN` on the active or process-bound network. A failed probe can
also yield `false`. Lease messages omit raw exception text, network identifiers and addresses.
During cancellation or replacement, audio and keepalive treat local socket closure as an orderly stop.
Logbot matches complete lease messages in the runtime section or a recognized raw log. Lines use LF
or CRLF and may start with `[HH:mm:ss.SSS] `. Each rule counts matches across the report and shows
the last matching line. Logbot uses the timeline to select the highlighted attempt independently of
these counts. Observations can come from different sockets or attempts. A mismatch affects only new
sockets created later by the lease that logged it. Existing connections keep their binding. Missing
lines alone do not establish the switch state.

For #313, `已连接其他系统 Wi-Fi，改用应用专属网络` identifies the effective PHONE
path with a confirmed different system WLAN. For explicit PHONE, `持久 MAC 建议等待复核`
reports the initial and current system WLAN classifications at eligible rescan points.
`当前=OTHER` followed by the private-path marker before suggestion timeout indicates
an early transition. A verified local suggestion can still win during the probe.
`NONE` and `UNKNOWN` give no evidence that the receiver is unreachable.
`WiFi: 申请应用专属网络` records the
request window and whether a BSSID was pinned or a band must be checked. Only
`WiFi: 已加入应用专属网络（热点核验通过 bindProcessToNetwork=true 新句柄=true …）`
records a verified specifier binding to a handle absent from the pre-request snapshot.
`新句柄=false` indicates a previously visible handle and `unknown` an unavailable
snapshot. A new handle alone cannot establish radio concurrency. Check for subsequent
loss or revocation and confirm `WIFI_JOINED`, first video and the default route separately.
`跳过重复绑定`, `跳过重复加入`, `已通过持久 MAC 网络建议加入` and `用户确认临时切换系统 Wi-Fi`
identify reuse, suggestion or user-authorized system paths.

For #345, `WiFi: network-bind` identifies the first private window (`private_first`),
the resend (`private_resend`), an already verified candidate (`verified`) or the
current Wi-Fi callback (`current`). Request snapshots include `owner` (`current`,
`replaced`, `released`, `unassigned`) and `candidate` (`wifi`, `unavailable`,
`unknown`) sampled when logging. An `onLost` callback may have already retired the
owner. The fields exclude network handles, names, addresses and exception text.

| `result` | Observation |
| --- | --- |
| `CANDIDATE_LOST` | A loss callback arrived during binding. |
| `CANDIDATE_UNAVAILABLE` | The handle could no longer be verified as live Wi-Fi. This includes an unavailable capability query. |
| `IDENTITY_CONFLICT`, `SUGGESTION_CHANGED` | The target check failed or the sampled suggestion changed. |
| `REQUEST_RELEASED`, `REQUEST_REPLACED`, `REQUEST_CHANGED` | The callback no longer owns the request, or another request won the slot. |
| `PROCESS_FALSE`, `PROCESS_EXCEPTION` | Android returned false or threw while binding the process. |
| `PROCESS_MISMATCH` | The call returned true but the process binding could not be confirmed. |
| `BIND_INVALIDATED` | A check blocked binding or delivery. For a local first attempt, `reason` identifies the failed eligibility check when available. |
| `LISTENER_EXCEPTION` | Loss monitoring could not be registered. |
| `RETRY_SKIPPED` | A check blocked the second call. Read `reason` on this line. |
| `RETRY_INVALIDATED` | The retry started and a later check blocked delivery. Read `reason` on this line. |
| `RETRY_BOUND` | The retry passed the final publication check on the original local handle. |

Both local paths check the current request, cancellation, target and route at
the first call, after readback and at publication. Both must stay off the active
route. Explicit system Wi-Fi mode keeps its existing behavior.

- The private specifier request retains Android's default `TRUSTED` requirement.
  Each window needs a pre-request snapshot and a new handle delivered to its own
  callback. A pre-existing saved handle, `INTERNET` capability or a visible
  mismatched specifier blocks delivery. The handle stays provisional until publication.
- A local suggestion must remain untrusted. It may advertise `INTERNET` from the
  start if the same owner's matching callback and live query agree, the capability
  is stable and the network has no `VALIDATED` Internet connection. A temporary
  observation during lookup can corroborate that match. Missing identity fields
  alone leave the active match intact. Passive evidence alone cannot qualify an
  `INTERNET` suggestion. A matching
  first suggestion can still be claimed during handoff. Loss before the listener
  is installed releases the unclaimed demand, subject to ownership and reservations.
  When the active request selects another network, its previous pending candidate
  expires immediately. Android may leave the original network connected without
  sending `onLost`. Selecting it again requires a new sample.
- For the first bind of an untrusted local suggestion without `INTERNET`, a
  complete location-enabled observation for this owner and handle can supply a
  masked SSID or pinned BSSID. An incomplete update cannot supply a new match.
  A conflicting name, pinned address, security type or required band invalidates
  that evidence. Neither observation can override loss, cancellation or a new owner.

Only `PROCESS_FALSE` can lead to one more process bind. That call and its
publication require a fresh, complete identity match. If Android masks the live
SSID or a pinned BSSID, the same active request must receive a complete matching callback
for this handle after the refusal. Both paths record the refusal generation on
callback entry, before any lock or query. A callback that entered during the
rejected call is too early, even if it finishes while the failure is logged.
An older matching callback cannot overwrite a newer complete match.
Location access, live security and any required band must still be verifiable.
Passive preparation and forced rejoin via suggestions still get one call each.
A second system refusal
produces another `PROCESS_FALSE`. No retry opens another picker.

| Eligibility `reason` | What blocked binding, retry or publication |
| --- | --- |
| `NOT_LOCAL`, `DISABLED` | The request lacks a local-only retry path, or the current policy disables retries. |
| `REQUEST_CHANGED`, `SUGGESTION_CHANGED` | The callback lost ownership or the original suggestion or sampled candidate changed. |
| `ACCESS_REVOKED`, `CANCELLED` | Precise location access or location services became unavailable, or this join was cancelled. |
| `CANDIDATE_UNAVAILABLE` | Wi-Fi capabilities could no longer be read or confirmed. |
| `TRUSTED` | The private request lost required trust or a local suggestion became trusted. |
| `INTERNET` | A private handle advertises Internet, or the suggestion lacks matching, stable evidence for this capability. |
| `VALIDATED` | An Internet-capable suggestion has validated connectivity. |
| `ACTIVE`, `ROUTE_UNAVAILABLE` | The candidate is the active network or the active-network query failed. |
| `IDENTITY_CHANGED` | Target identity conflicts or lacks required evidence. `evidence=redacted` marks a masked name or pinned address without sufficient callback evidence. |
| `CHECK_FAILED` | Another eligibility check threw. Exception details are omitted. |

After a mismatch or a possible side effect from an exception, cleanup checks
the process binding again. A pending side effect can be checked once on retirement.
If a previously owned handle cannot be read before a same-handle rebind and the
call fails, retirement still checks the original route before clearing it.
A successful same-handle bind after an unreadable snapshot preserves a known
borrowed route. Success alone does not establish that the app changed the route.
When releasing a confirmed binding, a readback exception or a refused unbind
leaves one check for the next release or request replacement. There is no polling.
An empty or different route ends ownership of the confirmed binding. Cleanup
leaves independent pre-existing routes and newer owners alone, including a new
owner of the same handle. `WiFi: network-unbind result=failed` records a rejected
or failed unbind call. Check `network.bound=none` after stopping. A route can
remain if no later cleanup runs or the final check cannot clear it.
Check `WIFI_JOINED`, `FIRST_VIDEO` and `NETWORK: default-route` separately, even
after `RETRY_BOUND`. Discovery alone does not confirm projection.

`无法读取完整热点身份，未绑定应用专属网络` means that the first identity check
could not finish. Nearby Wi-Fi access alone on Android 13+ can leave the SSID masked.
Use **Check location settings** to inspect the app's precise location permission or
enable location services, then reconnect. Once the same handle has passed the full
check, a later masked field alone does not indicate network loss. A conflicting
SSID, pinned BSSID, band or security type still revokes it, as does `onLost`.
`早期入网已停止，同凭据端点不再自动申请` means the waiting endpoint honored
the earlier stop. Android's `onUnavailable` alone cannot distinguish a user denial
from an out-of-range hotspot. The user can still explicitly retry.
`同一蓝牙链路重复下发相同热点凭据——沿用已有入网结果` means a repeated broadcast
matched a join on that Bluetooth link. A cached `KNOWN_SSID` endpoint and a full
endpoint share that result. After a stop, check that there is no second request,
cache eviction or SSID-only bind. A temporary frequency of zero can reuse verified
band information only for the original live request, handle, link and target.
Treat a subsequent identity conflict or revocation as a failed attempt even when
the process binding was briefly visible during handoff.
In PHONE mode, a suggestion timeout or a temporary private join failure must preserve
the cached target constraints. A saved, trusted network with the same SSID is
ineligible for automatic local binding. A successful restore requires a live binding
when handed off. If that binding vanished, a manual connection already in progress
can replace it even with automatic connections disabled. A stopped request cannot.

`首窗即将结束时界面返回前台，短等本次申请的网络回调` means the main activity
paused after the request and resumed near the first deadline without stopping.
The original request may wait until one second after that return within the total
budget. A silent request with no such lifecycle signal keeps its usual five-second
first window and 400 ms resend delay. The lifecycle signal cannot prove that a
picker appeared. Record whether the system picker registered its match callback,
whether it listed the target, and any user action separately from the application's
`onAvailable`, `onCapabilitiesChanged` and `onUnavailable`. A scan result alone
cannot establish that the picker received a matching candidate.

On Android 14+, a failed local-only `WifiNetworkSpecifier` request also logs
`WiFi: 应用专属网络失败阶段=<association|authentication|ip_provisioning|not_found|no_response|unknown>`.
The value records the platform's failure stage for diagnostics only; retry, fallback
and prompt behavior are unchanged.
While mcarplay is outside `onStart`..`onStop`, the visible-dialog sink is unregistered
so a new prompt has no host. Host loss, programmatic dismissal and prompt expiry
supply no user decision. Back or an outside tap on a foreground Wi-Fi failure
prompt stops that join, including waiting endpoints with the same credentials.
An explicit new attempt remains available.
Bluetooth may close normally after the network iAP session takes over (WinPlay
1.2.4 does this). An ACL disconnect must not stop a running Wi-Fi video sender.
The auto-stop path before video starts records `BT_LINK_CLOSED`; an explicit user
stop records `USER_STOP`. Automatic teardown must not be labelled a manual stop.
`COMPAT:` entries show the selected receiver family, pairing and Bluetooth policy,
and fixed rule IDs. They contain no additional raw device identifiers. See
[receiver compatibility](RECEIVER-COMPATIBILITY.md) for matching conditions and
version boundaries; a matched policy does not establish device support.
Repeated `ENONET` with an active Wi-Fi and `network.bound=unknown` calls for checking
an expired process network binding before treating it as an AirPlay pairing defect.
An uncaught exception is associated with the active attempt at capture time; this
does not prove that attempt created the failing thread. Inspect the stack and timing.

## 中文快速反馈

复现后点击首页 **导出脱敏诊断报告**，检查后分享文件。若应用意外消失，重新打开后立即导出，
不要先重装或清数据。请提供故障时间、步骤、接收端型号/固件、屏幕提示，以及是否有画面、声音和触控。

报告包含最近进程关键事件、阶段错误码、输入/发送计数、内存采样、堆栈和系统退出记录；
无需电脑、root 或 Shizuku，不会自动上传。“显示日志”只影响界面；长按日志导出按钮可取更大历史。
维护者可用上述离线脚本生成摘要。

推流时运行日志还会记录 CarWith 与手机编码器的 SPS/PPS 特征、透传/转码码流统计（含车机要关键帧距上个 IDR 的时间）、
车机时钟漂移、车机命令统计与结构、屏幕数据口回传或关闭，以及每分钟的 Wi-Fi 信号/速率、温控与电量（不含 SSID/BSSID）。

首页卡片按「蓝牙 › 入网 › 发现 › 配对 › 会话 › CarWith › 画面」显示每层状态与耗时、最近到达的里程碑和当前层还缺的那一步；
报告里对应 `STAGE_DURATIONS`、`MILESTONES` 和 `BLOCKED_AT` 三行，日志里是带 `milestone` 字段的 `MILESTONE` 事件。
各层相互独立：iAP2 认证通过不代表 AirPlay 配对成功。自蓝牙链路起 30 s 仍未激活会话时，卡片会提示艾瑞泽 8 车机此时会自行重置重连；
该窗口只在这台车机上观察到。

手机日志能确定已记录的阶段和事实，但不能保证还原所有车机内部故障，必要时仍需接收端日志。
“收到源数据”“已发送”“接收端显示/有声”是不同证据层级；分享前仍需检查自由文本中的隐私。


每个拨号循环轮次内，每台目标设备在实际发起 RFCOMM 拨号后记录一次 SDP 缓存摘要，拨号失败或超时也会记录；门闸拒绝而未拨号时不记录。
摘要标记由该轮次工作线程独占，旧轮次迟到返回不会占用新轮次标记。运行中的 `start()` 只唤醒原循环，不重置摘要标记。
摘要中的“接收端 iAP2(…caff) 服务=有”仅表示系统缓存中包含该 UUID；缓存为空或未发现它时，服务是否存在仍未确定。
缓存摘要不代表无线 CarPlay 的完整能力判定。未声明它的车机仍可能主动回连手机 `…cafe` 服务；
例如 2026-10-31 奇瑞实测。手机正常连接期间同时公告 CarPlay 能力 UUID，停止监听时一并撤销。

连接/源端排查包使用上面的构建命令，版本为 `0.1.3-rd-diag3-debug`，沿用 remote 调试桥。
新增 `BT-DIAG` 日志和 `BLUETOOTH_DIAGNOSTICS` 摘要，也可用桥命令 `get_bluetooth_diagnostics`
只读查看正在阻塞的连接、累计失败、配对/ACL 事件和回连接受/拒绝计数。固定摘要只保留原因、异常类型和必要数字；
仅 remote/debug 另外记录原始异常和实际地址。旧轮迟到回调不能覆盖新轮结果，没有新增权限或连接兜底。
本地公告成功不等于车机已识别；仍需用户在原车上复现，并反馈车机是否显示支持无线 CarPlay。
2026-11-06 起两项本机公告共用生命周期：任一监听结束或蓝牙关闭即撤销整组，`SERVER_STOPPED recordsReleased=true` 表示
本地注册与监听状态已清除；用户仍请求连接时可最多自动恢复三次，连续立即监听失败也受该上限约束。
重新注册仍只记录 `SDP_REGISTER outcome=OK evidence=LOCAL_REGISTRATION_ONLY`，不增加车机已识别或回连计数。
手动停止后不因蓝牙重开或旧恢复任务再次公告。实现与模拟器证据见 [HyperOS 手机兼容记录](HYPEROS-PHONE-COMPATIBILITY.md)。

独立自检失败时，先停正式连接并保持解锁，在前台运行「CarWith 出流自检」约 30 秒后导出。
`CARLIFE_SELF_TEST_DIAGNOSTICS` 和远程只读命令 `get_carlife_diagnostics` 会保留本轮/最近一次
入口请求结果与路径（已有会话附着、公开入口、root 旧版服务或原厂设置页）、后台状态、等待时长、最后失败端口、部分连入端口及协议/源帧计数。
诊断只观察原有七路连接，不额外探测端口。报告还列出 CarWith/CarLife 的启用、系统应用和权限状态，
以及 CarLife 服务声明；这些字段不能替代 CarWith 内部运行日志或证明某项未授权就是根因。

按用户要求，第三版仅在 `remote/debug` 取消导出脱敏，文件标记 `UNREDACTED_REMOTE_DEBUG` 并带 `-raw` 后缀。
手机调试页、重装续接和导出前均告知收集范围，导出默认带最近约 4MB 运行日志，并增加实际蓝牙/网络标识、
配对服务缓存、网络地址/路由、指定组件版本/权限/服务、签名指纹和本进程线程栈。已有日志中的凭据或线上报文也不再过滤。
standard 和所有 release 保持脱敏；服务器只读日志 API 仍按原规则脱敏。新版需重新复现，旧版已在源头删掉的内容无法恢复。

蓝牙抓包分析：普通应用不能开启或读取 HCI 日志，所以主界面「蓝牙抓包分析」改为分析系统错误报告。
开发者选项里把「蓝牙 HCI 信息收集日志」设为「已启用」（Android 13 的「已过滤」等于关闭），关开一次蓝牙后复现，
再「提交错误报告」并分享给 mcarplay，或在页面里选择 zip / `btsnoop_hci.log`。文件只在本机流式解析，不复制、不保存、不上传；
结果以 `BTSNOOP:` 写入诊断日志，包含时间、计数、CoD、EIR 命令中的 CarPlay/WiAP UUID、SDP 查询与续传，以及 PnP 记录里的
`VendorIDSource` / `VendorID`。定向查 PnP 时，即使回复只含所请求的厂商字段，也会显示这些字段。续传报错时仍保留已解出的记录。
摘要使用固定的抓包名称。手机侧日志记录发出的命令和 SDP 回复，车机入口和 RFCOMM 回连需结合车机侧结果。请分享分析摘要，保留错误报告原件。


### CarWith system-log export (remote flavor only, 2026-11-04)

The remote-debug settings page offers **导出 CarWith 系统日志** and a separate share button.
Reproduce the failure first, then export promptly: this reads recent buffers rather than starting a continuous recording.
The fixed bridge command `export_carwith_system_logs` performs the same local export and returns only its status/path;
it does not upload the system-log body or append it to the bridge's runtime log. Share the file explicitly after review.
There is no arbitrary remote shell or ADB command execution field.

Choose either an already running, authorized Shizuku instance, or grant the remote package development permissions from a computer:

```sh
adb shell pm grant com.mcarplay.app.rd android.permission.READ_LOGS
adb shell pm grant com.mcarplay.app.rd android.permission.DUMP
```

Root is not required for the ADB grant route. Keep the remote app in the foreground and allow the system's device-log prompt
when shown (Android 13+). A ROM may reject grants or restrict logs; permission granted is not proof of complete visibility.
Without Shizuku or READ_LOGS, export stops with these instructions rather than presenting this app's own log as system evidence.
Without DUMP, the ADB route marks service sections unavailable. To revoke these development grants:

```sh
adb shell pm revoke com.mcarplay.app.rd android.permission.READ_LOGS
adb shell pm revoke com.mcarplay.app.rd android.permission.DUMP
```

The report contains up to 2,000 recent logcat records for fixed CarWith/CarLife, CTA/security-center, activity-manager,
crash and lifecycle tags; two package-scoped service dumps; TCP listener state; and read-only feature/app-op values.
System activity-manager tags can also mention other apps. Each command retains at most 256 KB per output pipe, with
concurrent draining and a deadline (5 seconds; 30 seconds for the ADB logcat consent prompt). Exit, timeout and truncation
are reported independently; a saved file or missing event does not establish successful/failed component execution.
Files are always passed through `DiagnosticRedactor`, including on raw remote-debug builds, and saved separately to
`Download/mcarplay/mcarplay-carwith-system-*.txt`. Review before sharing; arbitrary third-party log text may contain private data.
The permissions, UI, collector and bridge command are all in `src/remote`; standard builds do not include them.
