# Cross-Brand-Adaptive-Motorcycle-Intercom

**騎行對講 · Ride Intercom**

Android 12+ 的跨品牌機車對講原型。每位騎士使用自己手機支援的安全帽藍牙耳機。無主機騎行 Mesh 讓附近手機透過 Bluetooth Classic 多跳傳送 Opus 語音。每支手機都可轉送，並可選擇用網路連接遠端騎士。房間以 16 台手機為設計上限，每台同時保留最多三條直連藍牙鏈路。16 人通話品質與手機同時連接安全帽耳機的能力待實機驗證。

[技術架構](ARCHITECTURE.md) · [開發與驗證狀態](PROJECT_STATE.md) · [實機驗證計畫](docs/TEST_PLAN.md) · [硬體相容性矩陣](docs/hardware-matrix.csv)

## 建立或加入房間

1. 兩台裝置開啟藍牙，允許「附近裝置」。各自要用安全帽耳機時，在 Android 藍牙設定配對自己的耳機。
2. 一人點 **建立房間**，同意 Android 的暫時可見提示，再複製 22 碼邀請碼。另一人點 **加入房間** 並貼上同一份碼，App 會搜尋並嘗試連線。
3. 可見時間到期後，房間內可點 **讓附近騎士找到我** 再開啟。房間內曾驗證的騎士斷線時會優先嘗試原位址重連。若免配對路徑在裝置上失敗，可在系統配對兩台後回到房間重試。

首頁與房間內都可編輯自己的顯示名稱，App 會記住設定。房間頁分別顯示「已進入房間 · 等待其他騎士」或「通話中」，並列出目前可連線的成員、顯示名稱及路徑。舊版或未設定名稱的成員會顯示為「騎士」加短識別碼。跨版本與跨路徑的實機顯示待測。

舊的 66 碼邀請碼仍可在新版加入，並沿用已配對的藍牙流程。舊 App 要加入 22 碼房間需先更新。免配對連線待雙機實測。純藍牙預覽版適用於彼此在藍牙範圍內的裝置。

房間維持無固定主機。各手機停留在相同房間即可，邀請碼產生者離開後，附近的藍牙群組仍可繼續。16 人通話與實地切換待測。

## 建置

需要 JDK 21、Android SDK Platform 35、Build Tools 35 和 Android SDK 的 `platform-tools`。設定 `ANDROID_HOME` 或在 `local.properties` 指定 `sdk.dir`。

```sh
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

APK 由本機除錯金鑰簽署。網際網路中繼使用 Node.js 22+。

## 開發規範

介面支援依可用寬度與系統字體調整操作排列。小視窗或大字體使用直排，較寬視窗並排操作，內文限制最大寬度並可捲動。實機顯示與輸入法驗證仍待測。

每次提交前執行 Android 建置、Lint 與 JVM 測試，並檢查訊號中繼的格式、語法和測試。

```sh
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
npm --prefix signaling ci
npm --prefix signaling run format
npm --prefix signaling run check
git diff --cached --check
```

Git 中的文字檔統一用 LF。Windows Gradle 啟動器 checkout 時使用 CRLF。CI 檢查 Git 中的換行和 Node 格式。Dependabot 依 [.github/dependabot.yml](.github/dependabot.yml) 每週檢查 Gradle、npm、GitHub Actions、Docker 及 Docker Compose。該設定進入預設分支後生效。

GitHub 擁有人可在 [Rulesets 設定](https://github.com/Xie-qwp1234/Cross-Brand-Adaptive-Motorcycle-Intercom/settings/rules) 匯入 [main 保護規則](.github/rulesets/protect-main.json)，要求透過 PR 更新並通過 Android 與 Node 檢查，同時保護分支免於強制推送和刪除。

## 營運服務

正式版由營運者部署一套服務，再以該 WSS 端點建置 App。TURN 短效憑證由伺服器提供。部署、憑證、埠及發行設定見 [營運服務手冊](signaling/deploy/README.md)。Repository 目前提供服務部署設定，尚未指定公開營運網址。沒有端點的除錯版可測試藍牙房間。

## GitHub 發佈

[GitHub Releases](https://github.com/Xie-qwp1234/Cross-Brand-Adaptive-Motorcycle-Intercom/releases) 提供 Android APK。除錯版在桌面顯示為「騎行對講（預覽）」，使用獨立的 Android 套件識別碼，可與先前使用原識別碼的舊版並存，並各自保存設定。GitHub 上的 APK 請從 Release 的 Assets 下載。Android 12+ 的純藍牙預覽版可測試房間功能。

Android 只允許以相同簽章覆蓋安裝同識別碼的 App。目前 GitHub 預覽版使用 CI 的除錯簽章。建立固定簽章前，個別預覽版之間可能需要重新安裝。

版本標籤會觸發 GitHub Actions 測試並建置 Linux x86-64 訊號中繼映像。容器通過健康檢查後，工作流程會將相同版本推到 [GitHub Packages](https://github.com/Xie-qwp1234?tab=packages)。預覽版使用獨立的版本標籤。

```sh
docker pull ghcr.io/xie-qwp1234/cross-brand-adaptive-motorcycle-intercom-signaling:v0.6.0-preview.2
```

私有套件需要具備讀取權限的 GHCR 登入。營運服務還需要依部署手冊設定 Caddy、coturn、公開 DNS 與 TURN 共享密鑰。發佈容器映像不會啟動公開服務。

## 實測入口

`docs/TEST_PLAN.md` 定義實體耳機、同車、跨網路、群組切換與鎖屏驗收步驟。用 `tools/analyze_latency.py` 計算同一段實際聲學錄音的兩個標記之差。畫面上的 RTT、Jitter 和封包遺失可用來診斷連線。
