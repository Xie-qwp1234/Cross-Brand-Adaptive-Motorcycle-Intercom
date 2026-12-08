# 技術架構

標示為「官方文件」的段落描述 API、規範或廠商手冊。標示為「工程推論」的段落描述本專案的設計、取捨及需驗證的行為。實體觀測寫入相容性矩陣，目前各項均待測。

## 無主機騎行 Mesh

所有手機執行相同的藍牙接聽、鄰居重連及轉送規則。邀請碼產生者沒有額外的權限或轉送責任。藍牙拓撲不依賴房主、根節點或根路徑，現存的相通子網在失去其他手機時仍可繼續播音。相鄰手機以 RFCOMM 與房間金鑰驗證連線，空中資料受鏈路加密保護。相容性受 Android 可同時維持的 RFCOMM 和耳機鏈路影響。

會上網的手機可建立對等 WebRTC Data Channel。訊號由 WSS 中繼，ICE 可使用 STUN／TURN。在 App 時鐘上，以僅走藍牙的定期公告辨識附近子網，優先使用可達的藍牙路徑。每個 Opus 封包以來源 ID 和序號去重，限制跳數與排隊時間，並標記是否已跨網路。封包跨網路後可再送到接收側的藍牙鄰居，一次通訊只有一段網路轉送。多個橋接點可傳遞相同封包，接收端只播放一次。中繼保留各發話者的已編碼串流，接收手機才解碼及混音。

房間以 16 位騎士為設計上限。各手機在自己的可見網路執行容量限制，WSS 中繼限制每個訊號房間 16 條連線。在互相隔離的藍牙子網之間無法同步席位。手機直接藍牙連線仍最多三條，透過相鄰裝置建立多跳路徑。這是 App 的轉送協定，與原廠耳機 Mesh 使用各自的網路。

### 音訊緩衝、序號與診斷

無主機模式以單一處理迴圈整合 RFCOMM 與 WebRTC 收件。收件佇列最多 48 筆，超過 60 ms 的資料不進入播放或下一跳。每條藍牙鏈路最多 16 筆待寫，超過 50 ms 的待送資料略過。慢寫計數與約 1,200 ms 的卡住重連保護分開。這些數值是工程設定，包含排程誤差。音訊在收錄時配置序號，Opus 編碼在運算執行緒執行。播放溢位時以保留下來的封包重新同步，多人混音超出振幅上限時等比例縮放。藍牙會保留房間內已驗證鄰居的位址，先用有間隔的退避重試原有路徑，再依需要探索附近裝置。離房會清除這些工作階段資料。

0.5.1 無主機封包攜帶 140 ms 的 App 排隊餘量。收件、轉送及 RFCOMM 送出前扣除測到的等待時間，播放也使用剩餘期限。餘量只限制 App 可觀測的時間。Android 與 WebRTC 內部排隊、空中傳輸和耳機輸出延遲仍待實測。

AudioTrack 獨立於麥克風執行，以 20 ms 為一個播放節拍。每個來源最多保留五幀，約 40 ms 起播以處理有限亂序，缺幀最多連續兩次進行 Opus 補償。過期幀丟棄，最後一條鏈路離開時清除 App 播放緩衝並要求清空 AudioTrack。固定主機模式也使用獨立 AudioTrack。

32 位元循環序號視窗接受最新序號以前 63 筆內尚未看過的亂序幀，拒絕重複、較舊及半圈歧義。已越過播放期限的序號不會補播。近期 128 個來源的重播歷史獨立於成員顯示；診斷計數不記錄聲音或憑證。

## 免配對的附近探索

**Android 官方 API。** Classic 探索可以取得附近可見裝置，Android 12 以上使用附近裝置權限。建立者以系統提示暫時開啟可見性，加入者透過 Classic 探索取得可供 RFCOMM 使用的地址。Android 公開的 insecure RFCOMM socket 可在無系統配對的情況連線。[探索](https://developer.android.com/develop/connectivity/bluetooth/find-bluetooth-devices) · [監聽 socket API](https://developer.android.com/reference/android/bluetooth/BluetoothAdapter#listenUsingInsecureRfcommWithServiceRecord(java.lang.String,%20java.util.UUID))

**App 設計。** 新邀請碼將 128-bit 隨機種子編成 22 個 Base64URL 字元，以 HMAC-SHA256 為房間識別碼、房間金鑰、RFCOMM service UUID 做獨立衍生。裝置使用房間 UUID 嘗試連線，再執行既有房間金鑰交握。媒體使用個別方向的 AES-GCM 金鑰。既有配對可用 secure client，舊的 66 碼邀請繼續使用原本固定 UUID 及已配對流程。掃描不取用 GPS 資料，候選僅在房間期間存放。連線中停止本 App 的掃描。

**實機待測。** OEM 的 Classic 探索、SDP、未配對 RFCOMM、耳機併用、可見性續開及重連均需雙機測試。

## 固定主機騎行房間的藍牙與網路承載

**官方文件。** Android 公開 API 支援已配對裝置以安全 RFCOMM socket 建立雙向資料連線。WebRTC Data Channel 可用 SCTP／DTLS 承載應用資料，並支援無序及限制重傳的設定。[Android Bluetooth](https://developer.android.com/develop/connectivity/bluetooth/connect-bluetooth-devices) · [RFC 8831](https://www.rfc-editor.org/rfc/rfc8831)

**工程設計。** 將耳機與手機的通話音訊當作輸入／輸出，手機的 RFCOMM 鏈路承載各相鄰節點之間的語音封包。遠端騎士和主機之間使用 WebRTC Data Channel、ICE 和選配的 STUN／TURN，訊號透過 WSS。每個封包包含 20 ms、16 kHz 單聲道 Opus 及序號，使用 Concentus 的 VoIP 編碼，目標編碼率 20 kbps。RFCOMM 是有序串流，App 的待送與待播佇列有限。WebRTC 使用無序、無應用層重傳的 Data Channel，傳送積壓時略過舊的語音。[Concentus](https://central.sonatype.com/artifact/io.github.jaredmdobson/concentus/1.0.2)

各節點將本機麥克風與其他分支混音，再把排除目的分支的訊號送往該分支。以同一條邊接到的訊號沿其他邊播放或轉送。每個目的端各自維護 Opus 編碼器與序列。所有路徑共用相同房間邀請碼。RFCOMM 兩端以新產生的識別碼驗證持有該金鑰，並以獨立的方向性 AES-GCM 金鑰加密語音。網路 SDP、ICE 與身分由房間金鑰保護，語音由 Data Channel 的 DTLS 保護。使用房間金鑰的成員屬同一信任域，主機可解碼並混音。騎行房間有獨立訊號名稱空間。

用通話期間的騎士 ID 對應備援鏈路。加入者在選擇已配對主機之後先嘗試 Bluetooth，連線逾時或中斷後以網路加入；恢復時由主機授予該騎士的藍牙路徑席位後切換有效路徑。主機每位騎士只選一條媒體路徑，已建立的網路連線可維持待命。可看到各路徑的實際參與者與序號遺失指標。藍牙是否可連與封包是否新鮮是此階段的切換依據。騎行房間使用一棵以主機為根的藍牙轉送樹。每台手機保有一條上游鏈路，最多三條下游鏈路，離主機最多四跳。驗證過的上游祖先路徑需排除本機及重複 ID，以防建立循環。各分支送出席位名單，由主機發放總數不超過 15 位加入者的許可，再逐層分發。分支中斷時撤回原路徑席位，下游各自重連。中繼只在有合法藍牙上游時提供下游轉送。此版本由單一主機管理房間，主機換手及原廠對講網路橋接仍在研究範圍。

**待實測。** Bluetooth Classic 資料與 HFP／LE Audio 同時工作時的相容性、連線距離、真實延遲、射頻互擾、斷線復原與鎖屏續航均需實機紀錄。

## 音訊生命週期

**官方文件。** Android 12 提供 `AudioManager.setCommunicationDevice` 和通訊裝置清單。選擇通訊輸出後，Android 同時選擇相符的輸入。應使用通訊裝置 API 取得 BLE 耳機路由。Android 14 起，麥克風前景服務須宣告服務類型及權限，使用中的錄音權限會影響從背景啟動服務的能力。[AudioManager](https://developer.android.com/reference/android/media/AudioManager#setCommunicationDevice(android.media.AudioDeviceInfo)) · [BLE Audio 通話指南](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/audio-manager) · [Foreground Service](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone)

**工程推論。** `IntercomService` 由可見 Activity 啟動，集中管理通話模式、Audio Focus、通知與部分喚醒鎖。優先順序為 LE Audio、HFP/SCO、有線耳機、聽筒、喇叭。藍牙耳機移除時重新選擇路由。系統收回通話焦點會結束工作階段。終止服務會釋放錄音、播放、PeerConnection、網路與喚醒鎖。手機廠商的省電策略和競爭的電話音訊必須實測。

- 音訊探針使用 `VOICE_COMMUNICATION` 錄音及合成測試音播放，回報 `AudioRecord`、`AudioTrack` 所見路由和取樣計數。擷取的麥克風音訊僅在記憶體內計算 RMS。
- 原有 WebRTC 音軌模式由 Android ADM 擷取及播放。系統提供且 ADM 可使用時請求平台 AEC 與 NS，WebRTC 啟用通訊音訊處理及 AGC；畫面顯示 WebRTC 回報的實際處理模式。作用效果取決於手機、耳機及韌體，須做近端回聲和風噪實測。
- 每台手機只有一條本地語音軌，供最多三個 `SEND_RECV` 連線使用。收到的音域由 WebRTC 播放及混音，傳送端只接本地麥克風。每個房間成員一個 PeerConnection，避免由 App 重複播放同來源。RTP/SRTP 的序列與接收處理由 WebRTC 負責。屬於實體的聲學回授仍需 AEC 與放置條件控制。[WebRTC 官網](https://webrtc.org/getting-started/peer-connections) · [Android WebRTC 套件](https://github.com/webrtc-sdk/android) · [RFC 7874](https://www.rfc-editor.org/rfc/rfc7874)

## 其他通話模式的 Transport Interface 與通訊路徑

`Transport` 定義承載的訊號連線、訊息和關閉事件。已實作的手機網路皆透過同一 WebRTC 引擎建立語音。耳機端點是 Android 音訊 I/O；原生耳機對講若能成立，須另驗證其音訊接口和群組互通能力後才可成為可選承載。

| 通訊管道 | 官方文件 | 工程推論與目前實作 |
| --- | --- | --- |
| Internet | ICE 收集候選端點並建立連線。TURN 提供 NAT 無法直接穿透時的中繼。 | 提供 WSS 訊號中繼與 STUN／TURN 輸入。四人全網狀有六條雙向連線，且各手機上傳至最多三名同伴。量測行動網路下的功耗及品質後再評估 SFU。 [RFC 8445](https://www.rfc-editor.org/rfc/rfc8445) · [RFC 8656](https://www.rfc-editor.org/rfc/rfc8656) |
| Wi-Fi Direct | 公開 API 支援裝置搜尋、群組建立與 Java sockets。 | 主機建立群組及手機內訊號中繼；加入者以系統配對結果提供的群組位址連線。需驗證網路介面及 Native ICE 候選端點可見性。 [Android Wi-Fi Direct](https://developer.android.com/develop/connectivity/wifi/wifi-direct) |
| Local-only Hotspot | Android 可保留由 App 啟動的本地熱點。熱點客戶端需加入本地 Wi-Fi。 | 客戶端由系統 Wi-Fi 設定加入，以閘道 IPv4 連線。可識別 Wi-Fi 路由時，訊號 socket 使用該 `Network.socketFactory`。P2P 介面若未以 `Network` 公開，由 OS 路由處理。離線 PeerConnection 省略網際網路 ICE 伺服器，trickle ICE 限私有 IPv4 host 候選。 [Local-only Hotspot](https://developer.android.com/develop/connectivity/wifi/localonlyhotspot) · [Network](https://developer.android.com/reference/android/net/Network) |
| Wi-Fi Aware | 裝置功能、目前可用狀態、附加、探索與資料連線是不同階段。可用性可能受其他 Wi-Fi 模式影響。 | 目前探針辨識能力、嘗試附加並快照可見網路。兩端 publish/subscribe、以 `WifiAwareNetworkSpecifier` 建鏈、個別 socket 綁網與媒體路徑仍須驗證。網路快照只說明 Android 可見狀態。 [Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) |
| 原生耳機對講 | Android 的 `BluetoothHeadset` 公開介面是 HSP／HFP 的代理。GATT 提供服務及特徵值，RFCOMM 需雙端支援對應服務。Sena 以 HFP 相容性說明 Universal Intercom 配對。 | 對講本身的控制、群組編組、原生對講收音／下行和與手機通話混音，均視型號及廠商接口而定。保留能力種類，正式通話使用 Android 支援的耳機通話路由。 [Android Bluetooth Profiles](https://developer.android.com/develop/connectivity/bluetooth/profiles) · [Android GATT](https://developer.android.com/develop/connectivity/bluetooth/ble/connect-gatt-server) · [Android RFCOMM](https://developer.android.com/develop/connectivity/bluetooth/connect-bluetooth-devices) · [Sena](https://community.sena.com/hc/en-us/articles/33939972570132-Universal-Intercom) · [Cardo](https://cardosystems.com/pages/support/spirit) |
| 研究中的 Wi-Fi 多跳 Mesh | Babel 規範描述具迴圈防護的動態路由機制。Android `Network` 公開介面提供應用程式 socket 綁定。 | 先用三支已持有的手機驗證中間節點能同時維持兩段鏈路，再評估使用者空間的路由通告與轉送。測試應包括訊息 TTL、來源與序列去重、路由逾時與震盪、漫遊、節點失聯和群組金鑰輪替。保留為研究路徑。 [RFC 8966](https://www.rfc-editor.org/rfc/rfc8966) · [Network](https://developer.android.com/reference/android/net/Network) |

## 既有 Wi-Fi／WebRTC 音軌模式的房間、加密與故障轉移

**官方文件。** WebRTC 使用 DTLS-SRTP 保護語音傳輸。透過受驗證的訊號將對端金鑰指紋交給 WebRTC 可提供身分綁定。[RFC 8827](https://www.rfc-editor.org/rfc/rfc8827)

**工程推論。** 舊房間邀請碼含獨立隨機識別碼與 256-bit 共享金鑰。新格式以 128-bit 種子衍生兩者。訊號中繼能看到房間 ID、臨時成員 ID、訊息大小及進出事件。SDP、ICE、已驗證的成員握手與路徑切換命令由 AES-GCM 保護，包含房間、發件人、收件人的驗證資料。每則訊息使用獨立隨機 nonce，通話期間以有界快取過濾重播。共享金鑰可證明成員持有邀請碼；持碼者具有同等信任權限。訊號中繼仍能拒絕服務或干擾加入和離開事件。App 全域關閉明文 HTTP。離線訊號有獨立的 `ws://` 配接器，只接受 loopback 或可驗證為同一 Wi-Fi／Wi-Fi Direct 私有子網的連線，並使用指定網路的 socket 或綁定 P2P 位址。網際網路訊號要求憑證驗證的 `wss://`，並停用重導。語音走獨立的 DTLS-SRTP，TURN 只轉送 WebRTC 封包。

每名成員用臨時 ID 排序決定 offer 發送者，並等待 SDP 設定成功才加入候選端點。網路或媒體失敗會釋放舊連線，以 750 ms 至 12 s 的有界退避加隨機延遲重連。在可用的備援模式中，房間成員預先設定相同 WSS 端點。群組中 ID 最小的參與者連續三個品質視窗觀測到 RTT 大於 400 ms、Jitter 大於 80 ms，或遺失率大於 12% 時，會送出已驗證的切換通知。這些值是工程初始設定。切換會重建連線並造成短暫中斷。通知能否送達取決於原路徑，備援要求各成員的網際網路仍可連線。

Wi-Fi 熱點和 Direct 的網路建立需要 Android 管理，並受無線晶片並行能力限制。兩者提供各自的加入流程。沒有可用的備援端點時，訊號及媒體會嘗試重連；系統撤銷本地 Wi-Fi 群組時提示重新建立。現階段觀察多網路並行，未做以 RTT 預測騎乘移動、無縫雙承載、離線路徑自動回切或協議聲學橋接。
