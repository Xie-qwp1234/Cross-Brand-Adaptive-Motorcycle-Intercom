# Cross-Brand-Adaptive-Motorcycle-Intercom

**騎行對講 · Ride Intercom**

Android 12+ 的跨品牌機車對講原型。每位騎士使用自己手機支援的安全帽藍牙耳機。無主機騎行 Mesh 讓附近手機透過 Bluetooth Classic 多跳傳送 Opus 語音。每支手機都可轉送，並可選擇用網路連接遠端騎士。房間以 16 台手機為設計上限，每台同時保留最多三條直連藍牙鏈路。16 人通話品質與手機同時連接安全帽耳機的能力待實機驗證。

[技術架構](ARCHITECTURE.md) · [開發與驗證狀態](PROJECT_STATE.md) · [實機驗證計畫](docs/TEST_PLAN.md) · [硬體相容性矩陣](docs/hardware-matrix.csv)

## 騎行房間

1. 每支手機安裝 0.5.1 或更新版本。各自配對自己的安全帽耳機，並在 Android 藍牙設定預先配對要直接互連的附近手機。
2. 每人選「無主機騎行 Mesh · 藍牙／網路」。任一人產生邀請碼並分享，同一房間的每支手機貼上相同邀請碼後按「開始通話」。App 會嘗試已配對的手機，也可以從清單指定藍牙鄰居。
3. **附近的 B、C、D、E** 只要還有彼此相通的藍牙路徑，就能繼續離線交談。任何一人可結束 App 而不用轉移房主。
4. **遠離的 A** 與附近任一支願意橋接的手機（如 B）填入相同的 `wss://網域/signal`，如有需要再填 STUN／TURN。A、B 均須可上網，C、D、E 可留空網路設定，繼續透過藍牙對講。若 B 的網路中斷，附近既有藍牙通話可繼續。若 D 也已設定相同端點且能上網，D 可提供另一條路徑接回 A。

固定主機的 0.4 房間仍可從下拉選單使用。無主機房間使用自己的藍牙與網路協定，參與者須選用同一種房間。0.5.1 的語音期限欄位需要所有無主機參與者一併升級。Cardo 和 Sena 耳機仍透過 Android 通話音訊接入。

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

各手機使用相同伺服器與房間邀請碼。訊號伺服器轉送加密的連線資訊；WebRTC 另外透過 ICE 選擇直連或 TURN。請使用支援 16 人騎行房間設定的 WSS 訊號中繼（隨 0.3.0 起提供）。無主機模式沿用此中繼，使用獨立的訊號房間。可填 `stun:your-stun.example.org:3478` 和 `turns:your-turn.example.org:5349?transport=tcp`，使用部署服務核發的短效 TURN 帳密。Repository 包含訊號程式與測試，實際跨網路服務需要可連線的 WSS 和 TURN 部署。

## 實測入口

`docs/TEST_PLAN.md` 定義實體耳機、同車、跨網路、群組切換與鎖屏驗收步驟。用 `tools/analyze_latency.py` 計算同一段實際聲學錄音的兩個標記之差。畫面上的 RTT、Jitter 和封包遺失可用來診斷連線。
