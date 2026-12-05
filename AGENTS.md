# Repository 工程規則

- 以 Android 12（API 31）為最低版本，優先採用 Android 公開 API。使用 Kotlin、Compose、Coroutines 和 StateFlow。語音由 WebRTC 與 Opus 處理。
- 系統使用使用者既有 Android 手機與安全帽藍牙耳機。相容性工作須維持免 Root、免刷韌體、免額外硬體與跨品牌。第一階段包含電話通話音訊的診斷。
- 將手機與耳機之間的音訊路由、手機間的網路承載、房間成員管理維持為獨立責任。未獲官方介面或實測證據的耳機原生能力保持不可選用。
- 變更連線路徑時確認麥克風與服務資源的生命週期、重試冪等性、加入上限、訊號驗證和收音迴圈防護。房間密鑰、TURN 憑證、熱點密碼、SDP、原始音訊須避免進入版本控制或常態日誌。
- 在保存變更前執行 `./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest`。修改網際網路訊號中繼時執行 `npm ci` 與 `npm test`（工作目錄 `signaling/`）。
- 在 `PROJECT_STATE.md` 記錄實作與驗證範圍。在 `docs/hardware-matrix.csv` 以實測項目編號記錄手機、OS、耳機、韌體、音訊路由、網路和佐證。官方文件、工程推論、實體觀測與自動化結果應各自標示。
