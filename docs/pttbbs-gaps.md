# 跟 pttbbs 原始碼的落差

pttbbs 原始碼（github.com/ptt/pttbbs，比對到 `fd5d8e26`）已經改了、App 還照舊寫法的地方。修好一項就從這裡拿掉，行為寫進 `docs/spec.md`。
括號裡的 hash 是 pttbbs 的 commit。

## 前提

- 線上的 ptt.cc 跟 pttbbs 原始碼很接近，改動幾天內就上線（拿掉 guest、刪文改成整頁表單都是這樣）。
  App 的真機 fixture（`core/src/test/resources/screens/`）比這份原始碼舊，下面這些都沒反映在 fixture 裡。
- ptt.cc（PTT1）用 files backend：只有信箱搬到 mailbox.svc（`c32e2eba`「as PTT1 runs now」），推文還沒換 nest.svc；
  PTT2 已經整個跑在 nest.svc 上（`c1319abf`）。`sample/pttbbs.conf` 裡 `CONFIG_NEST`、`CONFIG_RATING` 都是關的。
  所以 B 類（要開設定才會發生）現在碰不到 ptt.cc，PTT1 換過去時才會。
- pttbbs 原始檔是 Big5，讀之前 `iconv -f big5 -t utf-8 -c`。

## A. ptt.cc 現在就可能碰到，會出錯

### A1. 使用者名單搜尋找不到在線上的人

- App：`Session.inUserList` 按 `s` 打代號 Enter，PTT 跳到的那頁沒有他就 `pageDownTo` 只往後翻，最多 `USER_LIST_SEARCH_PAGES`（50）頁，翻完回 `NOT_FOUND`（「在使用者名單上找不到對方」）。
- pttbbs：`talk.c` 的 `userlist_search_online_user` 用名單快照算「排第幾個」：只數排在他前面、名單上會畫出來的人；`pickup` 畫一般區時，沒畫出來的人也佔位置。所以只會跳到他前面，差幾頁 ≈ 排在他前面、名單上不畫的人數 ÷ 20。
  - 不畫的人：隱身（任何人在名單按 `C` 就能隱身，下次登入還留著）、紫隱、把你設成壞人的、自己、朋友區與板友區的人（好友、與我為友、同板的）。
  - 「朋友」排序的一般區**不是照代號排**，是 utmp slot 的順序（`userlist_refresh_snapshot` 只有「來源」排序才排；slot 由代號的 hash 找空位，`mbbsd/cache.c` `getnewutmpent`）。最近進過的板還記著時，`partition_bfriend` 把板友搬到最前面。
  - 快照每 10 秒換一份（`USERLIST_SNAPSHOT_EXPIRE_SECS`）。他前面有人上下站，他的位置就前後移；往前移過目前這頁，只往後翻就再也翻不到。
  - 他剛上站 10 秒內，快照裡還沒有他，搜尋不跳。他隱身、打的代號剛好是另一個線上的人代號的開頭時，補完會選到那個人。
- 修法方向：
  - 先查網友（`my_query`）：《目前動態》是「不在站上」就不翻，說「不在站上或隱身」（跟名單上看不到他的條件一樣，`isvisible_stat`）；有動態就一定在名單上。
  - 翻頁上限照名單第 1 列「站上:N」算總頁數，或翻到編號繞回 1 就停；加時間上限。
  - 每隔幾秒（或翻了幾頁還沒找到）重按一次 `s` 打代號，用新的快照重新定位。
  - 回文章或信的作者時，在文章列表按 `w`（`b_call_in`）就能丟，不用走名單。

### A2. 開了兩階段驗證（2FA）的帳號登不進去

- App：`ScreenParser` 的 `Prompt` 沒有 2FA，`Session.login` 只看到第 20 列「請輸入代號」就回 `BadCredentials`（「密碼不對或無此帳號」）。自動登入、背景回來的重登也一樣。
- pttbbs：`daemon/logind/logind.c`，帳密對、`u_2fa` 開著時（`AUTH_RESULT_NEED_2FA`）在第 22 列畫「請輸入兩階段(2FA)驗證碼(6位限時數字 或8位救援碼):」（`TFA_PROMPT_MSG`），
  打錯畫「驗證碼錯誤！請確認後重新輸入。」（`7665e5cd`、`5bb97f4e`、`baa163dd`、`0e16ec8f`）。`U_2FA_NEWIP` 只有 IP 跟上次一樣才跳過，手機常換 IP。
- 個人設定區有「(2)FA 設定兩階段認證」。確定，限開了 2FA 的帳號。

### A3. 推文長度上限 App 多放了 2 byte

- App：`ArticleScreen.kt` 的 `pushProblem`：`PUSH_BYTES = 50`、`PUSH_BYTES_WITH_IP = 35`（`docs/spec.md`「推文」、`PushTextTest` 也是）。
- pttbbs：`bbs.c` 的 `comment()` 用 `bof_bbs_comment_width`（`bof/files/comment.c`）＝ 78−3−6−1−6（有 IP 再 −15）− 代號長度 − 1（冒號後面的空白，`7e78409d`：PTT1 一直是這樣），
  `getdata` 最多再收 `maxlength−1` 欄。實際能打的是 60 − 代號長度（有 IP 再 −15）：對齊的板（代號補到 12 字）是 48／33；不對齊的板看代號長度。
- 影響：49～50 byte（IP 板 34～35）的推文 PTT 默默截掉，App 自動答 y，送出去的推文少了尾巴。不對齊的板、短代號的人反而擋得太嚴。確定。

### A4. 回站外寄來的信，最後多一頁確認

- App：`MailScreen.kt` 的 `canReply` 只擋「[」「-」開頭的寄件人，站外信也有回信鈕；`Session.finishMail` 認不得多出來的那頁。`docs/spec.md` 寫不做寄站外。
- pttbbs：`mail.c` 的 `mail_ui_send_internet`（`7cca8ea7`）：存檔、選簽名檔之後清畫面問「信件即將寄給 … 確定要寄出嗎? (Y/N) [Y]」（讀一個鍵，n 以外都寄出）。
- 影響：App 約 3 秒後報「可能寄出了」，PTT 還停在那頁等鍵，之後每個操作都說認不出畫面。確定，只在回站外信時。要嘛擋掉站外信的回信，要嘛認這頁。

### A5. 「使用限制」「限速中」的整頁提示

- pttbbs：`activity_slow_alert` → `alert_screen("使用限制", " 限速中 ")`（`f369626a`）：先 `vkey_purge()` 丟掉已經送出的鍵、再任意鍵，按掉之後**繼續做**。
  `select_read`（看板裡搜尋）、`select_by_aid`（`#`）、`enter_board`、`read_post` 都會叫。查網友 `my_query` 先 `activity_nav_track`（`c72e2902`），被拒時整頁「使用限制 / 查詢」加任意鍵、不印資料。
  登入被 activity.svc 拒絕（logind `activity_resume`，`b4d9a0ef`）：清畫面印原因，連線留著一段時間才關、不收鍵。
- App：
  - `Session.runSearch`、`cursorInBoard` 的 `#`：把任意鍵當成「被拒絕」，按掉後等沒有搜尋結果的列表，等到逾時；`#` 誤報找不到這篇。
  - `Session.lookUpUser`：沒看到《ＩＤ暱稱》就回 null，查網友說查無此人，寄信前誤報「PTT 上沒有這個帳號」；被限速時按掉提示後等不到【休閒聊天區】，報走不到。
  - `Session.login`：被拒時回「等了 15 秒還沒等到預期的畫面」，原因只在終端畫面裡。
- 只在被限速、被拒時。可能。

### A6. 看板敘述右邊多了「[投票中]」「[樂透]」

- App：`ScreenParser.boardRow` 把第 30～63 欄整段當看板標題；分類根目錄的 `ClassEntry` 把 40 格敘述當標題。
- pttbbs：`board.c` 的 `brdlist_desc_tag`、`brdlist_format_tag_desc`（`879a6f80`、`80005ed9`）：有開著的投票標黃色「[投票中]」，否則樂透收注中標「[樂透]」（群組板不標），
  靠在敘述欄最右邊；敘述太長就截成「…」（投票中超過 25 格、樂透超過 27 格）。
- 影響：我的最愛、分類、即時熱門、`/` 關鍵字結果裡，那些板的標題後面多一段空白加標記，長標題被提早截短。不會壞，顯示不對。

### A7. 刪文可能不留「-」那一列

- App：`Session.deleteArticle` 刪完要看到原序號那篇變成 `deleted` 才算成功，不然丟錯誤；`mergedWith`、打序號 Enter 開文章都假設序號不會位移。
- pttbbs：`731ff8f0` 起只看 `SAFE_ARTICLE_DELETE_NUSER`（`include/common.h` 預設 50，`sample/pttbbs.conf` 沒設）：看板上當下不到這麼多人，刪掉的那列直接從 .DIR 拿掉，後面的序號往前移一號。
- 影響（ptt.cc 沒自己設這個值的話）：Test 這種小板自刪其實成功了，App 卻報錯（`--e2e-write` 也會失敗）；小板只要有人刪文，App 記住的列表就錯位，可能開錯篇。可能。

### A8. 密碼送出後的空窗可能被當成密碼錯

- App：`Session.login` 認為伺服器還在處理密碼時畫面仍是 `PasswordPrompt`；實際上畫面安靜 80 ms 看到的是 `Page.Login`，就回密碼錯。
- pttbbs：logind 的 `draw_check_passwd` 把第 21 列換成「正在檢查帳號與密碼...」；帳密對了之後先問 activity.svc（`activity_start_query`，最多 `ACTIVITY_SVC_VERDICT_MS` 250 ms，`b4d9a0ef`、`756513f7`），
  這段時間畫面只剩第 20 列「請輸入代號…」，判定之後才畫「密碼正確！ 開始登入系統...」。
- 影響：偶發地把正確密碼說成密碼錯。可能。

## B. 要站方開了設定才會發生（PTT2 已經開了）

### B1. 推噓評分（`CONFIG_RATING`；開 `CONFIG_NEST` 就一定開）

- `Q` 文章資訊：`bbs.c` 的 `view_postinfo`（`1f6ffdf0`、`bdb7e3e6`）下框線是純的「└───┘」、最下面是指令列（(Q)價格列表、(C)留言數列表、(V)推噓明細、(X)轉錄記錄、(←)離開），不再 `pressanykey`；
  價格那列是「│ 價值:N Ptt幣  留言:N  推:N  噓:N  轉錄:N」。
  App 的 `Session.articleInfo` 與 `cursorInBoard`（搜尋結果裡的改標題、刪文、編輯都先走這裡）等任意鍵，會逾時；之後送的鍵被當成框的指令，`Q` 會切到價格列表，列表的日期欄變價格，整條連線的列表都讀不到。
- `Z` 推文數搜尋：`read.c` 的 `ask_score_predicate`（`037eb311`、`5c7e08e8`）提示換成「搜尋推噓數高於多少 (<0則低於) 的文章 [C留言數 V推噓數]: 」或「搜尋留言數高於多少的文章 …」，
  留言數模式打不進「-」。App 等「搜尋推文數」，會逾時。
- 列表推文數那一欄：`readdoent`（`86cb447d`、`5c1cd6bb`）沒有 `BRD_SCORE` 的板是留言數（沒有 X、「爆」照 `hot_comment_color`），有的是 `%` 評的推噓分數。字的格式一樣，App 標成推文數、配色照推文數，意思不對。
- 可以先做：`Q` 文章資訊兩種框都認，PTT1 開了也不會卡住。

### B2. 推文改走 nest.svc（`CONFIG_NEST`）

- 顯示：`comments.c` 的主題（`904baa9a`、`ea9fe3d6`、`0c3e3973`、`01dc2b11`、`6b8e3151`、`baf205a5`、`9dda80e2`）。預設「單純易讀」畫成「代號: 內容 …… MM/DD HH:MM #12」：沒有推／噓／→、沒有 IP，編輯過的是「#~12」；
  一則最多 15 列，後續列是「→ 」加空白；刪除、移除的是灰字「留言已刪除」「留言已移除 (理由)」。另有「經典醒目」「對齊顯示」「經典批兔」主題。
  App 的 `Push.kt` `parsePush` 要第 0 欄是推／噓／→、第 67 欄是時間，全部推文會被當成本文（不會閃退）。
- 輸入：`bbs.c` 的 `comment()`、`vtuikit.c` 的 `vtextarea`（`912b1526`、`a6f8fd6c`、`b7c2dbb7`、`78c550a6`、`ea3f2999`、`2e57f0e5`、`f9d3ae61`、`fda79cd8`、`3a3770c0`）：
  X 不再問推／噓（推噓改成 `%` 評分），上面一列「請輸入留言 (Tab/Ctrl-I 改為多行)」（每條連線第一次多三列 >>No 說明），最下面「代號: 」；
  單行 Enter 後問「確定要送出嗎？[y/N]: 」；超過 60 欄變多行區，Ctrl-X 送出、問「確定要送出嗎? (Y/S)送出 [N/E]繼續編輯 (Q/A)放棄: 」。「推文」都改叫「留言」（`COMMENT_STR`）。
  App 的 `ScreenParser` `COMMENT_PROMPT`（要推／噓／→ 開頭）與「確定[y/N]」都對不上，`Session.push` 會逾時，推文完全壞掉。
- 編輯器：`nest_get_post_body` 只給內文（`912b1526`、`739614ca`、`70eac0da`），沒有推文、站簽、編輯紀錄。`Session.insertReplies` 找不到推文會放棄；`replaceBody` 有退路。

### B3. 推文可以編輯（`CONFIG_COMMENT_EDIT`；開 `CONFIG_NEST` 就一定開）

- `bbs.c`（`e2f23648`、`722c4229`）：在自己推過文的文章按 `E`，先問「編輯: [1] 文章內文 [2] 我的推文 [q] 取消: 」。`Session.editArticle` 只等編輯器或任意鍵，會逾時，提示留在畫面上，下一個打的序號被當成選項。
- 編輯過的推文時間前面的空白換成「~」（第 66 欄），`parsePush` 不受影響，只是不會標「已編輯」。

### B4. 板主標「待查證」（`CONFIG_SUSPICIOUS_MARK`）

- `bbs.c` 的 `read_post`（`3f868d13`、`16626e11`）：`FILE_SUSPICIOUS` 的文章先 `more(FN_FILE_SUSPICIOUS_DESC)` 一頁說明，再開文章。列表上這種文章推文數欄空白、作者欄變暗。
- App 的 `Session.goToArticle` 看到第一個「瀏覽」就當成文章：說明頁被當成整篇（沒有標頭、100%），在說明頁按 X 沒反應，推文會逾時。

### B5. 編輯器狀態列拿掉 `r`（`CONFIG_EDITOR_DBCS_RAW_MODE` 設 0）

- `674d8e2f`：預設 1，狀態列照舊；設 0 變成「║插入│aip║」。App 的 `EDITOR_STATUS` 要四個字母，發文、回文、編輯、寫信的編輯器全部認不出來。

## C. App 一直沒處理的（pttbbs 沒改，但 App 會卡住或說錯）

- 板主在禁止推文的板按 X：`bbs.c`（`db2e6d86`）先問「此板目前禁止推文，要以管理身份強制推文嗎？ [y/N]: 」。`Session.push` 認不出，等到逾時。一般人還是「抱歉, 禁止推文」。
- 看板不給噓（`BRD_NO_DOWNVOTE`）：選單不列「2.給它噓聲」，答 2 被 PTT 默默改成 →。App 選噓，送出去的是 →。
- 存檔被內容檢查擋下（`edit.c` `content_check_saved`）：跳警告、任意鍵、回到編輯器。發文、回文、編輯共用的 `Session.afterSave` 沒處理回到編輯器，會說「可能已經發出去」（寫信的 `finishMail` 有處理）。
- 信箱超過上限（`check_mailbox_quota`）：登入時跳「您保存信件數目 N 超出上限 M, 請整理」直接進信箱，超過 40 倍要整理到不超過才放行；【私人信件區】按左鍵只把游標移到 R、不離開。App 登入一直推 Enter 到逾時，`goToMainMenu` 從私人信件區退不出來。
- 登入途中要打字的畫面：使用者條款更新（要打 y）、沒有聯絡信箱（`check_register`）、`check_bad_clients` 問卷。App 推 Enter 過不去，登入失敗。
- 沒有權限的看板（`brdlist_hidden`）畫成「X」＋「[隱板]」「[禁入]」＋「<目前無法進入此看板>」：App 當成一般看板列出來，分類欄是被切開的「[隱」。
- 連線特徵：WebSocket 的 User-Agent 是 OkHttp 預設的、SSH 是 JSch 預設的識別字串，翻頁都加送 Ctrl-L。pttbbs 把 User-Agent 的程式名稱傳給 activity.svc 分辨腳本（`64c719e7`、`756513f7`），
  被 CPU 上限踢掉的連線會回報（`8c494928`，commit 說的是看文章時一直送重畫的 bot）。activity.svc 的規則不在原始碼裡，App 會不會被當成腳本限速沒辦法確認。

## D. 只是註解或文件過時

- 看板列表：人氣欄沒人的板一律三個空白，沒有「V」（`879a6f80`，投票改用 A6 的標記；`Models.kt`、`docs/spec.md`「我的最愛」）。
  「爆」一萬人以上的四種色一律會出現、1000～1999 人是 `1;37`（`1e3d2ddb`、`2c2f8beb`；`Models.kt`、`HomeScreen.kt`、spec 說要站方開 `EXTRA_HOTBOARD_COLORS`）。
  看板連結的記號是「＠」、只有站長和群組長看得到（`d1df0f75`；`ScreenParser` 註解寫「☆」）。
- `Session.kt`、`docs/spec.md`「分組討論區」說「只有一個看板的分類 PTT 直接進那個板」：pttbbs 沒有這個邏輯，是【分類看板】那一項本身就是看板。spec「即時熱門看板」說沒有專用的鍵：Ctrl-Z 再按 `t` 可以到（App 用不到）。
- 刪文只剩整頁表單（`c5874f53`）：`ScreenParser`、`Session`、`Page.kt`、spec 還寫「疊在列表上」的問法也認。
- 文摘搬進精華區（`c0ce95bf`）：`ScreenParser` 標記列表裡的「*」「#」不會出現了。還沒投票的人，標題列中間是「本看板投票中,請按 V 投票」（`879a6f80`），spec 說中間是板標題不完全對。
- 推文：函式是 `bbs.c` 的 `comment()`，那一列由 `bof/files/comment.c` 的 `bof_bbs_format_comment` 組（`f14acf1a`），`FormatCommentString` 已經刪掉（`Push.kt` 註解、spec「文章」寫的是 `recommend`、`FormatCommentString`）。
  寬度公式要再扣冒號後的 1 個空白（見 A3）。板主刪掉的推文留下的那列寫「(板主 移除 某人 的推文: 理由)」。
- 引言改成進編輯器之前寫進檔案（`018cacba`，`edit_quote_into` 取代 `do_quote`）：提示字、列號、內容都沒變，只是 `Page.kt`、`Session.kt`、spec「寫信、回信」「回文」、`ReplyPostTest`、`MailWriteTest` 引用的函式名過時。
- 使用者名單：`ScreenParser` 註解寫的 `draw_pickup`、`showtitle` 是 `userlist_renderer`、`userlist_header`（`34d6e7c8`）；代號欄寬 13～15。spec「水球」與 `Session.inUserList` 寫的找不到人的原因不完整（見 A1）。
- 伺服器一連上就送 `ESC[?7l` 關掉自動換行（`051bb6f8`、`09226433`）：`Terminal.kt` 忽略「?」開頭的私有模式、`ScreenBuffer` 寫滿 80 欄會折行。pfterm 不會寫超過最後一欄，影響很小。
- fixture：`login-wrong-password.txt`（示意）的錯誤訊息與列號跟 logind 的 `ERR_PASSWD`（第 21 列「密碼不對或無此帳號。請檢查大小寫及有無輸入錯誤。」）不一樣；
  `login.txt` 與 README 的「或以 guest 參觀」要站方開 `CONFIG_GUEST_URL` 才會出現（`285fd63f`、`7f15edc1`）；`favorites-search-prompt.txt` 的內容只有我的最愛列表，沒有 README 寫的搜尋提示。

## 比對過、沒有差異

- 登入：logind 的代號、密碼提示與列號、重複登入、錯誤嘗試紀錄、沒寫完的文章、歡迎畫面；主選單與【休閒聊天區】【個人設定區】【個人檔案】【私人信件區】；新信提醒「你有新信件」。
- 看板列表：欄位、標題列、第 1 列、最下面的標籤、翻頁、`d`、`M`、`a`、`s`、`/`、補完、空的分類、進板的投票詢問。
- 文章列表：`readdoent` 的欄寬與順序、置底、被刪、鎖文、進板畫面、`/`、`a`、`#`、跳至第幾項、沒開評分時的 `Q` 框、改標題、自刪表單、「+」「~」。
- 讀文章：pmore 的進度列與「(←)離開」、翻頁按鍵、標頭、「※ 發信站:」「※ 文章網址:」「※ 編輯:」、files backend 的推文列格式與推文流程。
- 發文、回文、寫信、回信、讀信、信箱列表、查詢網友的欄位、使用者名單的版面與按鍵。
- 終端：pfterm 送的跳脫序列 App 都處理；客戶端照舊收 Big5-UAO。
