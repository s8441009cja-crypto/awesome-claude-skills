# YT 下載器（Android）

把 YouTube 影片下載成 **MP4 影片** 或轉成 **MP3 音樂** 的 Android App。
核心使用 [yt-dlp](https://github.com/yt-dlp/yt-dlp) + FFmpeg（透過 [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) 函式庫內建於 App 中），不需要任何第三方伺服器。

## 功能
- 貼上連結或在 YouTube App 按「分享 → YT 下載器」直接帶入網址
- MP4：最佳 / 1080p / 720p / 480p / 360p（優先選 H.264 + AAC，相容性最好）
- MP3：320 / 192 / 128 kbps，並寫入標題等中繼資料
- 支援播放清單整批下載
- 前景服務 + 通知列進度，切到背景或關螢幕也會繼續下載，可隨時取消
- 「更新 yt-dlp」按鈕：YouTube 改版導致下載失敗時，按一下即可線上更新解析核心
- 檔案儲存於手機 `下載/YTDownloader` 資料夾
- 支援 Android 7.0（API 24）以上

## 安裝
1. 依手機 CPU 選擇 APK（不確定就選 `arm64-v8a`，近 7 年的手機幾乎都是）：
   - `arm64-v8a`：一般 64 位元手機
   - `armeabi-v7a`：較舊的 32 位元手機
   - `x86_64`：模擬器 / 部分平板
2. 把 APK 傳到手機並點開，依提示允許「安裝未知來源應用程式」。
3. 第一次開啟會花幾秒解壓 yt-dlp 元件，狀態顯示「就緒」後即可下載。

## 自行建置
需要 JDK 17+ 與 Android SDK（platform 35）：
```bash
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
# 產出：app/build/outputs/apk/release/*.apk
```
### 正式簽章
在專案根目錄放一份 `keystore.properties`（已列入 `.gitignore`，不會上傳）：
```properties
storeFile=release/signing/ytdownloader-release.jks
storePassword=你的密碼
keyAlias=ytdownloader
keyPassword=你的密碼
```
有這個檔案時 `assembleRelease` 會用正式金鑰簽章；沒有則退回 debug 金鑰（僅供測試）。
**金鑰檔與密碼務必備份**：遺失後就無法再發佈可「覆蓋安裝」的新版本。

## 程式結構
| 檔案 | 說明 |
|---|---|
| `MainActivity.kt` | 介面、分享連結接收、權限請求 |
| `DownloadService.kt` | 前景服務，執行 yt-dlp 並更新通知 |
| `Downloader.kt` | yt-dlp 參數組合、初始化/更新、存檔到「下載」資料夾 |

## 注意事項
請只下載您擁有權利或已獲授權的內容（例如自己上傳的影片、創用 CC 授權內容）。
下載 YouTube 內容可能違反 YouTube 服務條款，使用者需自行承擔責任。
