# 測試、錄影、抓畫面

寫或改 `app/src/androidTest/`、`scripts/ci/record.sh`、fixture 之前先讀；每次 push 前要跑的指令在 `CLAUDE.md` 的「在 VM 內驗證」。

## JVM 測試（主要的測試）

- `core/src/test/`：`Big5UaoTest`、`TerminalTest`（跳脫序列、全形字、夾在字中間的顏色、捲動、同步輸出）、`ScreenParserTest`（吃 fixture）
- `core/src/test/.../transport/FakePtt`：用 `mockwebserver3` 開的假 ws.ptt.cc。連上送第一個畫面，之後照收到的 frame 換畫面（畫面是 fixture 文字，
  送出前用 CUP 一列一列定位、編成 Big5-UAO）。`received` 記下 App 送的每一個 frame（`Session.send` 一次一個 frame）
  - 輸入框照 pttbbs `vgetstring` 打一個字畫一個字、收到 Enter 才算數：`Session` 打完字會先看畫面對不對、再按 Enter，所以一次打的字與它的 Enter 在 `received` 裡記成一筆
    （`frames` 才是真的收到幾個 frame）。推文的輸入框與 Ctrl-R 的訊息視窗由各個測試的腳本自己回顯
  - `ballBeforeFrame(n)`：水球搶在 App 接下來送的第 n 個 frame 之前到，那個 frame 的第一個鍵被拿去收水球；`hangUpAtFrame(n)`：第 n 個 frame 生效了，還沒回畫面就斷線
  - 連假 PTT 一律用 `core/src/test/.../ptt/FakeConnections`（每個測試類別一個，`@After` 叫 `close()`）：`connect` 連上之後**等到第一個畫面**才回來。
    假 PTT 是連上之後才送第一個畫面，JVM 剛起來時可能晚超過 `QUIET_MS`；不等的話，測試接著叫的 `goToFavorites` 之類會把還沒畫的空白畫面當成畫完了
  - `WebSocketTransportTest`：Origin、binary frame 進出、一個字拆在兩個 frame、對方關掉時 `read` 回 null
- `core/src/test/.../summary/ClaudeClientTest`：用 `mockwebserver3` 開的假 api.anthropic.com：送出去的請求（金鑰、模型、effort、整篇文章）、
  串流回應接成摘要、追問時帶著文章（標成可以快取）、摘要與前面的問答、被拒絕／中途斷掉／HTTP 錯誤各說成什麼、取消會關掉連線。不連真的 Claude API
  - `SessionTest`：登入流程（提示疊在同一畫面、重複登入答 y 只答一次、密碼錯、過場畫面不按 Enter、斷線馬上失敗）與走到各頁按了哪些鍵、
    整篇文章一頁一頁翻（真機錄的 7 頁）。假 PTT 的畫面是真機錄的 fixture，按鍵反應照真機；每次回應都慢 300 ms（比 `QUIET_MS` 久），
    確定 Session 不會拿按鍵之前的畫面當答案
  - `ListShiftTest`：對著會位移的假看板（`ShiftingBoard`）：別人刪文、搜尋結果重算、回應分兩段到、鍵還沒回應就被取消、在終端畫面換了別篇，
    開文章、推文、刪文都不落到別篇
  - `WaterBallRaceTest`：推文、刪文、改標題、搜尋、開文章時，水球搶在每一個 frame 之前各到一次（`Races.kt` 的 `everyFrame`：先沒有水球跑一次數有幾個 frame，
    再一個 frame 一條連線平行跑）：做出來的要跟沒有水球時一樣，不然就要丟例外而且 PTT 上什麼都沒變。發文、回文、寄信、我的最愛、丟水球的在各自的測試類別裡（`aBallRacingAnyKey…`）
  - `LostConnectionTest`：推文、改標題、刪文在每一個 frame 之後斷線：PTT 已經做下去的要丟 `UnconfirmedException`（不確定），還沒做的才是單純的斷線
  - `ArticleReplayTest`：重播真機錄影（`recordings/article-pages.txt`），每頁認得出來、網址的 OSC 8 不變亂碼、接起來是整篇
  - `LongLineTest`：有太長的行（被 PTT 折成好幾列）的文章一行都不漏、不重複：一頁一頁讀、先到底再補中間、讀完又從中間任何一行重讀一頁、複製全文，
    3000 篇亂數排的文章，跟結尾有折行時「第 y/y 頁」還沒到底；好幾行都寫滿時挑對折的那行、結尾有空行。對著照 pttbbs `pmore.c` 寫的假閱讀器（`Pmore`：折行、行號、頁數、
    百分比、PgDn／End／Home／`:` 行號）
  - `MailWriteTest`：寄信、回信（`sendMail`／`replyMail`）的畫面辨識與按鍵：先查收件人（PTT 會補成別人的不寄）、私人信件區用上下鍵選「站內寄信」、
    收不到／今日免費額度用完（答 n）、存檔之後沒寄出去與認不出來（可能寄出去了）、回信的採用原標題／新標題／引用原文、信箱變了、系統信、帳號被重新註冊。
    主選單、私人信件區、信箱列表是真機的 fixture，寄信與回信的畫面照 pttbbs `mail.c` 排的
  - `ReplyPostTest`：回文到看板（`replyPost`）的畫面辨識與按鍵：`y` 之後的「回應至」三種、已結案、看板變了不回、採用原標題／新標題、引用原文、
    內文打在引言上面、引言太多（e 回編輯器放棄，不強制寫入）、存檔之後認不出來（可能發出去了）。
    列表、板規、存檔提示、「順利貼出佈告」是真機的 fixture，`y` 之後的提示與回文表單照 pttbbs `bbs.c` 排的；
    真機的 `y` 提示、回文表單（`reply-prompt`、`reply-form*`）在 `RealActionScreensTest` 認，列號、字跟照原始碼排的一樣
  - `FakeEditor`：照 pttbbs `edit.c` 寫的假編輯器（游標、插入、刪行、一行滿 511 byte 怎麼切），`ActionsTest`（編輯文章、推文下面的回應）、
    `ReplyPostTest`、`MailWriteTest` 共用：打一段 312 個中文字的，下面的推文、「※ 引述」都要完整
- `app/src/test/`：`CleanManifestTest`（守門）、`ArticleListTest`（點哪一列送哪篇）、`MailFormTest`（寫信頁：收件人、標題長度、回信的預設標題、離開前問不問）、
  `ReplyPostFormTest`（回文頁：預填的標題、改過的標題長度、內文不能空）、
  `PendingSendsTest`（送到一半頁面重建是同一份；失敗訊息等有人看才說、說過不再說，不確定的不說失敗）
- SSH 那邊只能在真機或 CI 測

## 畫面 fixture 與錄影（`core/src/test/resources/screens/`、`recordings/`）

- `screens/*.txt`：`ScreenParser` 的測試資料，每個檔案是 24 列文字（顏色不留）。**大多是真機錄的**（哪些不是見該資料夾的 README）
- `recordings/*.txt`：`tools/capture` 錄的一段連線，bytes 與按鍵各帶毫秒，格式在 `core/.../record/Recording.kt`。
  `Fixtures.replay(名稱)` 餵進 `Terminal`，回傳每次送出按鍵之前的畫面；終端模擬的問題（例如 OSC）只有原始 bytes 測得出來。
  放進 repo 前只留需要的那段（`article-pages.txt` 只有打開文章到翻完的那幾個事件），使用者的我的最愛之類的不要放

### 錄真的畫面

**雲端 VM 走 WebSocket 連得到真的 PTT**（`--ws`；SSH 的 22 埠被擋）。guest 被站方關了（回「請改用網頁版」），一定要用帳號登入。
帳密**不要貼進對話**：使用者在雲端環境的設定（session 標題列的環境選單 → Edit → Environment variables）加 `PTT_ID`、`PTT_PASSWORD`，
新的 session 起來才讀得到；在 VM 裡用 `:login` 登入，兩個都不會印出來、不會寫進檔案；印在終端機上的畫面也會遮帳號與 IP（工具的輸出會留在對話紀錄裡）。
只看不寫：不發文、不推文、不寄信；會寫的功能用下面的 `--e2e-write`，只在使用者要求時跑。
JVM 走 proxy 的設定在 `JAVA_TOOL_OPTIONS` 裡已經有了，不用另外設。

```bash
tools/capture/build/install/capture/bin/capture --ws
```

**端對端**：`capture --e2e [看板]` 用 App 的 `Session`（同一份程式碼）照 App 的順序走一次真的 PTT——登入、我的最愛、
我的最愛整份（超過一頁的話翻完；再把游標放到第 2 頁讀一次；只印數字不印板名）、進板、
載入更早的兩次、開推文最多的那篇翻到最後、推文切成一則一則（推文列都要切得出來，「? 同一人同一分鐘、沒接起來」給人看該不該接）、
標頭（標題要跟列表上的對得上）與簽名檔、等寬的列、網址各幾個、檢查新推文（重讀回第一頁）、
複製全文（`wholeArticle`，要跟一頁一頁讀的一樣、做完回到列表）、文章資訊（`articleInfo`：那篇與最後一篇置底文按 `Q`，要讀到代碼、網址是這個板的、回到列表）、退回、重整（退出重進要回到最新那頁）、開置底文、在文章裡重整、
看板裡搜尋（標題：列表上最常見的分類字，開結果裡最新的那篇、重讀、搜尋結果的重整（重搜）、載入更前面的結果；作者；同標題（那篇拿掉「R: 」的標題，看板長按的「尋找同標題文章」）；推文數高於 30；找不到的關鍵字；
退回整個列表）、退回我的最愛（整份再讀一次要一樣）、再進一次同一個板（要回到最新那頁）、
首頁另外三個分頁（【分類看板】、第一個分類與它的第一個子分類、退回我的最愛、即時熱門看板、從熱門的列表進板、信箱、
讀最新一封**已讀的**信、退回我的最愛；信只印幾封、未讀幾封、讀到幾行，不印寄件人、標題、內文，失敗時也不印畫面）——印出每一步的結果與毫秒，只看不寫。
站方對搜尋有頻率限制，一次只搜 6 次，不要連著跑很多次。
改了 `Session`、`ScreenParser`、`Terminal`、`Push` 之後在 VM 跑一次（要有 `PTT_ID`、`PTT_PASSWORD`）。
推文對不對齊是看板的設定，至少跑一個有對齊（MobileComm）、一個沒對齊（Soft_Job）的板：

```bash
tools/capture/build/install/capture/bin/capture --e2e MobileComm
```

每一步印「✓」或「✗」，最後一行是「全部走完」或「有步驟失敗」；有步驟失敗時 exit code 是 1（`--e2e-write` 也是），不必去讀印出來的字。

**時間量測**：`--e2e` 走完之後印一份——每次送鍵之後 PTT 的回應分幾段來、段跟段隔多久（`core/.../record/Timing.kt`），
用來看 `Session.QUIET_MS`（畫面多久沒變就當它畫完）該是多少：

- 送鍵到第一段的時間、一次回應分幾段、段跟段間隔的中位數／90%／99%／最長
- 安靜時間設成 30／50／80／100／150 ms 時，比它長的間隔各有幾個，其中「畫到一半」的幾個：
  那一段到了之後已經認得出是最後那種頁面（`ScreenParser`）、內容卻還沒到齊，安靜時間比這個間隔短就會把它當成畫完。
  還認不出來的（過場畫面、PTT 自己在等）`Session` 本來就繼續等，不算。這是近似值：`Session` 每一步等的條件更嚴，實際會出錯的不會比它多
- 最長的 15 個間隔各在哪一步、當時認成哪種頁面

只印數字、步驟名稱與頁面種類，沒有畫面上的字。分段跟網路有關，要在想知道的網路上量：加 `--ssh` 走 SSH（App 預設的連線方式；
雲端 VM 的 22 埠被擋，在自己的電腦跑），不加走 WebSocket；VM 經 proxy 從國外連，數字只能當參考。
錄好的錄影（`recording-時間.txt`）用 `--timing` 分析，不連 PTT：

```bash
tools/capture/build/install/capture/bin/capture --e2e MobileComm --ssh
tools/capture/build/install/capture/bin/capture --timing tools/capture/out/recording-時間.txt
```

**會寫到 PTT 的**（發文、推文、回文、改標題、編輯內文與在推文下面回應、刪文）另外是 `capture --e2e-write`，**只在使用者明確要求時跑**：
程式寫死只在 **Test 板**、只動自己剛發的那一篇（每一步之前確認列表上那篇的作者是自己），推文推在自己的文章上（PTT 只給 →），
最後刪掉；中途失敗也會把那篇刪掉。回文是回自己那篇兩次（採用原標題＋引用原文、新標題＋不引用），讀回來對標題、內文、引言之後各自刪掉。順便走找看板（板名補完「Mo」「M」、中文「測試」），發文、刪文之後 PTT 的訊息畫面會印出來。

```bash
tools/capture/build/install/capture/bin/capture --e2e-write
```

**搜尋與重整會不會跳掉**：`capture --search-refresh 看板 情境`（**只看不寫**）照 `BoardScreen` 併列表的寫法跑搜尋、開文章、退回、載入更早的、重整，
每一步對結果符不符合搜尋條件、序號連不連續、開到的是不是點的那篇。情境用逗號接：`board`、`author`、`title`、`push`、`repeat`（作者搜尋連著重整）。
VM 上一次回應通常一段到齊，碰不到「畫到一半」：加 `--slow 種子 --gap 毫秒` 把回應隨機切成兩段、後半段晚到。
併列表用的是 App 同一個 `updatedWith`，什麼時候併是照抄的（`SearchRefresh.kt` 的 `ListModel`），改了 `BoardScreen` 要一起改。

```bash
tools/capture/build/install/capture/bin/capture --search-refresh Gossiping repeat --slow 1 --gap 40
```

`capture --partial 錄影檔` 不連 PTT：把每次回應在每個位置切開，看畫到一半、內容不對的列表會不會被當成畫完了（`Page.Drawing`）。
剩下的應該只有回應最前面十幾個 byte（還沒開始畫，整份都是舊的）。

`capture --search-shift-write`（加 `--second` 是另一組）**會寫到 PTT，只在使用者要求時跑**：寫死只在 Test 板，用兩條連線，一條發 4 篇再刪、
讓「作者＝自己」的搜尋結果序號往前移，另一條當 App，看開文章、重整、推文、刪文、改標題會不會落到別篇。只動自己剛發的，最後都刪掉。
兩條連線登入要隔二十幾秒（「登入太頻繁」）。

在自己的電腦上也能錄：

```bash
./gradlew :tools:capture:installDist
tools/capture/build/install/capture/bin/capture
```

Windows 用 `gradlew.bat` 與 `tools\capture\build\install\capture\bin\capture.bat`。預設走 SSH（跟 App 一樣），加 `--ws` 走 WebSocket。
用 installDist 跑，`:pw` 輸入密碼時不會顯示；`./gradlew :tools:capture:run -q --console=plain` 也能跑，但密碼會顯示在畫面上。

每送一次就等畫面安靜 0.5 秒，印出 24 列與辨識結果，同時寫進 `tools/capture/out/`（在 `.gitignore` 裡）：

| 檔案 | 內容 |
| --- | --- |
| `recording-時間.txt` | 收到的 bytes（base64）與送出的按鍵，各帶毫秒；給測試重播 |
| `screens-時間.txt` | 每一步：送了什麼、辨識成哪一頁、24 列文字；給人看 |
| `名稱.txt` | `:save 名稱` 另存的畫面（fixture 格式） |

**個人資料**：帳號換成同樣長度的 `x`、IP 的數字換成 `0`（三種檔都是，存檔時才換，所以帳號在錄到一半才知道也沒關係）。
停在「請輸入代號」或「請輸入您的密碼」時打的字，不管是帳號還是密碼都不寫進檔案、而且都會被遮；`:pw` 打的密碼不寫進檔案。
交出去之前還是打開 `screens-*.txt` 看一遍。

| 輸入 | 動作 |
| --- | --- |
| 文字 | 送出那段文字；`\r` 代表 Enter，`Stock\r` 就是板名連 Enter 一次送出（跟 App 一樣） |
| `:pw` | 輸入密碼 |
| `:login` | 用環境變數 `PTT_ID`、`PTT_PASSWORD` 登入（雲端 session 用；送帳號、等密碼提示、送密碼） |
| `:enter` `:up` `:down` `:left` `:right` `:pgup` `:pgdn` `:home` `:end` `:esc` `:space` `:tab` `:bs` | 按鍵 |
| `:note 文字` | 在錄影裡留一句話（「接下來進 Stock 板」），重播時看得懂在做什麼 |
| `:save 名稱` | 另存目前畫面 |
| `:quit` | 結束並存檔（中途斷線也已經存了） |

### 錄一次完整的流程（照 App 的按鍵順序，約 5 分鐘）

照 App 會送的鍵一步一步打，錄到的就是 App 會遇到的畫面；每一頁 `:save` 一張。

1. 連上後打帳號（會自動加 Enter）。想錄密碼錯誤的畫面：先打錯一次密碼，`:save login-wrong-password`，再打一次帳號
2. `:pw` 輸入密碼。之後跳出來的提示照 App 的答法：重複登入 `y\r`（會踢掉手機上同一個帳號的連線）、刪除錯誤嘗試 `y\r`、請按任意鍵 `:enter`、認不出來的畫面 `:enter`。
   每一種提示都 `:save`（`login-duplicate`、`login-delete-failed`、`login-anykey`…）
3. 主選單：`:save main-menu`，然後 `f\r`
4. 我的最愛：`:save favorites`，然後 `s`、`Stock\r`（游標移到 Stock）、`:enter`（進板）。有板規就 `:save board-rules`、`:enter`
5. 文章列表：`:save article-list`。打畫面上某一篇的序號加 `\r`（例如 `735478\r`），再 `:enter` 開文章
6. 文章：`:save article`，`:pgdn` 翻一頁 `:save article-page2`，翻到最後一頁 `:save article-last`，`:left` 回列表
7. 置底文：`:end`、`:enter`，`:save article-pinned`，`:left`
8. `:left` 回我的最愛，`:quit`

把 `recording-*.txt`、`screens-*.txt` 與存下來的畫面交給 Claude（貼在對話或放進 repo 都可以），
就能一次把 fixture、`ScreenParser`、`Session` 的按鍵序列與假 PTT 都照真的改。

## 模擬器上的測試（CI）

`record.sh` 依序：`DeviceTest`、`GestureTest`（都不錄影）→ `DemoRecordingTest`（錄影）→ release 版冒煙測試（打開沒閃退、看到登入頁）。
模擬器**不連 PTT**：連不連得到不一定，也不該把真的帳號放進 CI。

- `DeviceTest`：只有真機才測得到的事，現在是 AndroidKeyStore 加解密帳密、文章裡的動圖（`ImageDecoder` 解得開、會換格、畫的時候放大到滿；模擬器是 Android 9，走寫暫存檔那條路）
- `GestureTest`：離開打字的頁（編輯、發文、回文、寫信）與刪文途中的文章頁，用真的觸控：橫著滑、返回鍵、轉螢幕。
  打了字要走要先問、送出途中不離開、PTT 上剛好做一次；另外測推文途中轉螢幕、改標題之後文章頁是新的標題，
  與推文、改標題、刪文 PTT 不給做時（`MiniPtt.refusal`）跳出的 toast（不在 App 的視窗裡，等系統送的無障礙事件）。
  App 接 `MiniPtt`（有狀態的假 PTT，不連網路，底圖用 core 的畫面 fixture），用反射換掉 `Connection` 建立連線的函式；
  送出途中用 `MiniPtt.delayMs` 拖長。結果在 `gesture-test.txt`，沒過的會多一張 `screenshots/failed-測試名.png` 與 `gesture-logcat.txt`
- `DemoRecordingTest`：展示流程，用 UiAutomator 操作（真實時間、動畫會播）。不要用 Compose test rule、不要用 `ActivityScenario`，
  找元件用 `UiTest.waitFor` 每 0.1 秒輪詢。元件找到之後畫面又重組了，按之前要重新找一次。
  用 `By.text(...)`，要用 testTag 時用 `res("tag")`（root 已開 `testTagsAsResourceId`）。
  對話框（`AlertDialog`、`ModalBottomSheet`）是另一個視窗，吃不到 root 那個設定：裡面的元件要用 `res(...)` 找，對話框的 `modifier` 加 `DialogTestTags`（設定頁的對話框、「修改標題」加了）。
  每個操作之間停 1～1.5 秒；全長控制在 150 秒內（`screenrecord` 上限 180 秒）
- release 冒煙測試沒有測試 APK，靠 `uiautomator dump` 找 `login_button`

## 看 CI 的結果

`record.yml` 把結果 force-push 到 `media` branch：`demo.mp4`、`frames/`（每 2 秒一張影格）、`screenshots/`、
`gradle-build.txt`、`device-test.txt`、`instrument.txt`、`logcat*.txt`、`info.txt`（branch、commit、run 連結、狀態）。
雲端 session 用 `git fetch origin media && git show origin/media:info.txt` 讀，影格用 `git show origin/media:frames/010.png > /tmp/f.png` 再看圖。
