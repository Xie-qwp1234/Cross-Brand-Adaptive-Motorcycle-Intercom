# Cross-Brand-Adaptive-Motorcycle-Intercom

**騎行對講 · Ride Intercom**

Android 12+ 的跨品牌機車對講原型。近端騎士的手機以 Bluetooth Classic 多跳中繼 Opus 語音，遠端騎士透過網際網路加入同一個房間。每位騎士可使用自己手機所支援的安全帽藍牙耳機。房間由一支手機主持，最多 16 位騎士（含主機）。每支手機最多接三支下游手機，離主機最遠四跳。藍牙與網路共用 16 個席位，滿房語音品質與同時連耳機的能力待實機驗證。

[技術架構](ARCHITECTURE.md) · [開發與驗證狀態](PROJECT_STATE.md) · [實機驗證計畫](docs/TEST_PLAN.md) · [硬體相容性矩陣](docs/hardware-matrix.csv)

## 騎行房間

1. 每人先將安全帽耳機配對至自己的手機。附近騎士另外在 Android 藍牙設定把自己的手機與**主機或已加入的中繼手機**配對。
2. 主機在 App 選「建立騎行房間 · 藍牙／網路」，產生邀請碼並開始。純近距離房間可留空網路訊號端點，無需 Wi-Fi 或伺服器。
3. 附近騎士選「加入騎行房間 · 藍牙優先」，貼上同一份邀請碼，開始後從清單點選已配對的主機或中繼手機。任何已獲藍牙房間授權、且距主機少於四跳的加入者都可接受下游。
4. 有遠端參與者時，主機與需要遠距或備援的騎士事先填入相同的 `wss://網域/signal`，依網路需求填 STUN／TURN。遠端騎士使用「透過網路加入」。一位騎士可走藍牙，另一位同時走 WebRTC。
5. 選過藍牙主機的騎士在連線失敗或斷線時會嘗試網路備援。已配置網路時，App 每 12 秒嘗試一個藍牙候選，輪試原本選的裝置和 Android 識別為手機的已配對裝置；藍牙重新通過房間驗證後恢復近端路徑。中繼失去上游時，下游各自重連或切到已設定的網路。畫面顯示各騎士目前使用的語音路徑。

同一房間指定一位主機。所有語音由其轉送至其他騎士，主機退出會中斷房間。騎行房間有獨立協定，所有參與者須安裝包含此功能的 App 並使用「騎行房間」介面。Cardo 和 Sena 耳機透過 Android 通話音訊接入，原廠 Mesh 網路與耳機獨立入網仍屬研究範圍。藍牙中繼兩端須更新至 0.4.0。

## 建置

需要 JDK 21、Android SDK Platform 35、Build Tools 35 和 Android SDK 的 `platform-tools`。設定 `ANDROID_HOME` 或在 `local.properties` 指定 `sdk.dir`。

```sh
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

APK 由本機除錯金鑰簽署。網際網路中繼使用 Node.js 22+。

## 音訊驗證與其他通訊模式

先在 Android 藍牙設定中配對安全帽耳機，確認耳機可接聽通話。開始及設定群組時保持手機解鎖，並授予麥克風權限。藍牙權限有助辨識耳機，通知權限讓鎖屏時可由通知結束通話。

| 模式 | 操作 |
| --- | --- |
| 耳機音訊驗證 | 選擇「耳機音訊驗證」後開始。對安全帽麥克風說話以觀察 RMS 和實際輸入。按「播放測試音」並確認聲音來自耳機。 |
| 網際網路 | 一人產生房間邀請碼，其他人貼上同一個邀請碼。各手機填入同一個 `wss://網域/signal`，並按網路需求設定 STUN / TURN。 |
| 同車手機熱點 | 主機選擇「建立手機熱點」並產生邀請碼。加入者用 Android Wi-Fi 設定連上主機顯示的 SSID，再選「加入離線房間」。以該 Wi-Fi 的閘道 IPv4 填入 `ws://閘道IP:8765`。 |
| 同車 Wi-Fi Direct | 主機選擇「建立 Wi-Fi Direct 群組」並產生邀請碼。加入者用相同邀請碼選「加入 Wi-Fi Direct 群組」，點選主機裝置，再處理 Android 的配對提示。Android 12 須允許精確位置，部分手機也要求開啟位置服務。 |

兩種離線模式可選填網際網路備援。同一房間想切往網際網路的手機須事先填入相同的訊號端點，並有可用的網際網路；經過 NAT 的手機可能需要 TURN。邀請碼等同房間的共享金鑰，請在參與者之間私下傳遞。Android 會顯示服務通知，App 也提供結束與靜音控制。

## 網際網路訊號中繼

```sh
cd signaling
npm ci
npm test
npm start
```

中繼在 `127.0.0.1:8765` 提供 `/signal` WebSocket 與 `/health`。跨網路連線時，在既有伺服器或託管服務的 HTTPS 反向代理上轉接 WebSocket。代理須提供可信任的 TLS 憑證。以下為 Caddy 設定範例。

```caddyfile
voice.example.org {
    reverse_proxy /signal 127.0.0.1:8765
    reverse_proxy /health 127.0.0.1:8765
}
```

各手機使用相同伺服器與房間邀請碼。訊號伺服器轉送加密的連線資訊；WebRTC 另外透過 ICE 選擇直連或 TURN。16 人騎行房間需要更新 App 與 WSS 訊號中繼至本版。網路騎士應使用同一版本加入，以使用相同的房間類型。可填 `stun:your-stun.example.org:3478` 和 `turns:your-turn.example.org:5349?transport=tcp`，使用部署服務核發的短效 TURN 帳密。Repository 包含訊號程式與測試，實際跨網路服務需要可連線的 WSS 和 TURN 部署。

## 實測入口

`docs/TEST_PLAN.md` 定義實體耳機、同車、跨網路、群組切換與鎖屏驗收步驟。用 `tools/analyze_latency.py` 計算同一段實際聲學錄音的兩個標記之差。畫面上的 RTT、Jitter 和封包遺失可用來診斷連線。
