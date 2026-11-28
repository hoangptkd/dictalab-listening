# Kế hoạch triển khai DictaLab AI English Teacher

Đọc cùng [phạm vi và 17 kịch bản nghiệm thu](AI_TEACHER_SCOPE.md) và [đối chiếu mã nguồn](AI_TEACHER_REPO_AUDIT.md). Các endpoint, tên bảng và hợp đồng bên dưới là **đề xuất triển khai**, chưa tồn tại ở commit khảo sát. Bản đầu làm trên web. UI iOS hiện chỉ hỗ trợ một phần sản phẩm.

## Quyết định kiến trúc

Dùng **hội thoại thoại theo lượt qua HTTP**. Học viên nói → nhận dạng lời nói (STT) → một lần gọi model sinh lời đáp có cấu trúc → tổng hợp giọng (TTS) → trình duyệt phát. Người học không được ngắt lời AI nên không cần xây đường song công trong bản đầu. Core sở hữu phiên, profile, quyền gửi lượt và kết quả. AI API giữ credential và xử lý provider. JS giữ quyền điều khiển mic và bằng chứng phát xong trên thiết bị. Điều kiện chọn đường này là phép thử đầu sprint 1 chứng minh được hai ngôn ngữ, nhịp hội thoại và audio tạm.

```mermaid
flowchart LR
    Web["Web · mic, player, card, check"] -->|cookie và CSRF| Core["Core · phiên, lượt, mode, quyền"]
    Core --> DB[("PostgreSQL Core · transcript, check, profile")]
    Core -->|audio tạm| STT["AI API · STT mới"]
    Core -->|context ngắn| Text["Text gateway hiện có · JSON đã kiểm"]
    Core -->|lời đáp đã chốt| TTS["AI API · bộ tổng hợp TTS hiện có"]
    TTS -->|WAV qua Core| Web
    DB --> Views["Core → Learning History và Progress của Teacher"]
```

### Vòng đời của một lượt và Listening Check

```mermaid
flowchart TD
    A["Teacher phát · mic khóa"] --> B{"Đã phát hết tự nhiên?"}
    A --> K["Khi được hỏi: hiện Knowledge Card lúc bắt đầu giải thích"]
    B -->|Lỗi hoặc hủy| X["Giữ trạng thái chưa phát đủ · không mở check"]
    B -->|Có| C{"Có check hợp lệ và còn đúng buffer?"}
    C -->|Không| M["Mở lượt learner"]
    C -->|Có| Q["Pause Voice · UI tiếng Việt · mic khóa"]
    Q -->|Replay| R["Phát lại chính buffer · không gọi provider"]
    R --> Q
    Q -->|Skip| M
    Q -->|Submit| G["Chấm MCQ bằng code hoặc chấm ý Short Answer"]
    G --> F["Feedback ngắn · tự mở lượt learner"]
    F --> M
    M -->|Auto hoặc Tôi đã nói xong| P["Mic khóa · STT → một lời đáp → TTS"]
    P --> A
```

* Bắt đầu bằng thao tác chọn mode/cho phép mic và mở AudioContext. Teacher chủ động chào/hỏi ngay. Mọi thao tác bàn phím/mic đi qua cùng điều kiện nhận lượt. Chỉ ghi khi `learner`; vô hiệu capture và hủy frame/buffer muộn ở `preparing`, `playing`, `checking`, `closed`. Mặc định auto: cần có tiếng nói thật trước, có khoảng đệm cho ngập ngừng, không gửi im lặng đầu lượt. Manual tắt hẳn tự kết thúc. Dùng fixture có khoảng nghỉ giữa câu để chọn ngưỡng sau khi nghe thử.
* Core lưu lời Teacher đã chốt nội bộ, cấp ID lượt và trả card nếu có. Trình phát riêng chỉ giữ WAV/decoded buffer của **một lượt**. Ràng callback với session, turn và lần phát. Sau khi toàn đoạn chạy tự nhiên, gửi ACK cho Core. Dừng, tua cuối, lỗi decode, autoplay bị chặn hoặc rời trang đều không phải ACK. Không suy ra con người đã hiểu từ ACK. Trình duyệt có thể phát lại cục bộ nếu loa bị chặn trước khi phát.
* Check là gợi ý tùy chọn trong **cùng** kết quả model. Chỉ cho phép trong Teacher, có lý do sư phạm, lượt tiếng Anh được phát và còn đủ buffer. Model cung cấp đoạn căn cứ đúng nguyên văn trong lời đáp cuối, câu hỏi Việt, loại, lựa chọn/đáp án chuẩn và giải thích Việt. Core xác nhận đoạn căn cứ thuộc đúng source, ID/khóa hợp lệ, loại trừ card cùng lượt và nội dung lộ đáp án. Nếu chưa đủ điều kiện thì tiếp tục giao tiếp. Hỏi về chi tiết thực sự có thể nghe, kiểm tra ngữ nghĩa bằng fixture và mẫu nghe tay. Không sinh audio mới cho check.
* Sau ACK, server chỉ trả dữ liệu để làm bài. Mic vẫn khóa cả khi Replay. Submit hoặc Skip dừng replay, chỉ một quyết định thắng. MCQ so ID theo khóa server. Short Answer gửi câu hỏi, ý cần hiểu, trích đoạn liên quan và câu trả lời Việt cho một lượt chấm ngữ nghĩa. Phản hồi và đáp án ngắn nằm trên UI, mic tự trở lại khi giải quyết xong, không bắt người dùng xác nhận. Nếu chấm lỗi/UNKNOWN, hiện “Chưa chấm được”, cho hội thoại tiếp tục, ghi riêng chưa chấm và không tăng số sai. Skip ngay lập tức, không gọi grader. Xóa buffer khi đóng check hoặc khi lượt không được chọn làm check. Lượt tiếp theo nối mạch theo câu hỏi hội thoại đang dở.

### Từ bắt đầu tới History và Progress

```mermaid
flowchart TD
    Start["Chọn Teacher hoặc Free"] --> Prof["Đọc profile ngắn · tạo session mới"]
    Prof --> Talk["Teacher mở lời từ mục tiêu hoặc Free theo chủ đề"]
    Talk --> Act["Hội thoại · role-play · card khi hỏi · check nếu thích hợp"]
    Act -->|Yêu cầu rõ đổi mục tiêu| Goal["Ghi cùng trường goal với UI"]
    Goal --> Talk
    Act -->|Teacher gợi ý kết thúc| Decide{"Learner muốn kết thúc?"}
    Decide -->|Tiếp tục| Talk
    Decide -->|Kết thúc| Close["Đóng một lần · cố định transcript"]
    Act -->|End hoặc ngắt kết nối| Close
    Close --> Sum["Summary theo chứng cứ + số đếm check"]
    Sum --> Hist["Learning History · chi tiết sau phiên"]
    Sum --> Obs["Cập nhật quan sát và next focus"]
    Obs --> Evidence{"Đủ bằng chứng qua nhiều phiên và bối cảnh?"}
    Evidence -->|Có| Change["Đổi mức và ghi thời điểm, lý do"]
    Evidence -->|Chưa đủ| Keep["Giữ mức hiện có"]
    Change --> Progress["Learning Progress"]
    Keep --> Progress
```

## Hợp đồng để triển khai

**Web và Core.** Tạo nhánh giao diện trong [router SPA](../src/main/java/com/dictalab/web/SpaController.java), [app.js](../src/main/resources/static/js/app.js) và [index.html](../src/main/resources/static/index.html). Dùng API helper cookie/CSRF, hủy request, xử lý focus hiện có. API đề xuất dùng tiền tố `/api/v1/teacher` cho cả hai mode. Giữ nguyên quyền tài khoản và chính sách sử dụng của hệ thống.

| API đề xuất | Đầu vào, kết quả và điều kiện |
|---|---|
| `POST /sessions` | `requestId, mode, topic?`; cùng request trả cùng ID. Mỗi lần vào học mới dùng request mới. Đọc profile và tạo lượt chào. Với learner mới ở Teacher, lưu trạng thái làm quen đã xong/bỏ qua bằng hành động trong buổi. |
| `POST /sessions/{s}/turns` | Gửi binary learner đã chốt + request ID và phiên bản kỳ vọng, chỉ khi đến lượt. Kiểm bytes, MIME, độ dài sau giải mã. Server tạo transcript learner và reply draft, trả ID turn và card công khai nếu có. Không trả nội dung transcript. |
| `POST /sessions/{s}/turns/{t}/speech` và `POST …/{t}/played` | Endpoint đầu tổng hợp từ draft đã lưu, trả WAV một lượt qua Core, `no-store`. Endpoint sau nhận ACK phát hết từ player hiện tại, trả quyền nhận learner hoặc một check công khai. Không ghi WAV vào đĩa và không tạo URL audio dùng lại sau phiên. Request trùng không sinh audio lần hai. |
| `POST /sessions/{s}/checks/{id}/resolve` | Một trong `submit(choiceId hoặc answerVi)`, `skip`, kèm request ID. Chỉ ở đúng phiên/turn/check mở. Response gồm trạng thái, feedback cho submit và quyền tiếp tục. Replay hoàn toàn ở client. |
| `POST /sessions/{s}/heartbeat`, `POST /sessions/{s}/end` | Heartbeat đánh dấu kết nối kể cả khi learner đang nghĩ hoặc replay. End, rời view và cơ chế hết hạn dùng chung thao tác đóng. Có thể đóng ở mọi trạng thái. Không cần End thành công tại browser để giữ lượt đã lưu. |
| `GET /sessions`, `GET /sessions/{s}` | Danh sách lịch sử chỉ bao gồm phiên đóng thuộc owner, hỗ trợ cursor, `from, to, topic, skill, q`. Chi tiết trả summary/status và transcript theo thứ tự khi đã đóng. Với phiên đang mở chỉ trả trạng thái công khai nếu cần đồng bộ request; refresh không tái tạo phiên hoặc media. |
| `GET /profile`, `PUT /profile/goal` | Profile gồm bốn mức, mục tiêu, nhật ký thay đổi và lý do. Cập nhật nhận `goal, expectedVersion, requestId`; lệnh rõ từ lượt thoại gọi cùng service, có liên kết turn. Không chấp nhận thuộc tính level từ client. |

**AI và chi phí.** Tận dụng [text gateway](../services/ai-generation/app/text_gateway.py) với schema phiên bản nhỏ ở Core. Lượt bình thường dùng một STT, một lần sinh JSON lời đáp và một TTS; lượt mở đầu bỏ STT. JSON gồm `spokenText, language` và các trường tùy chọn `card{term,meaningVi,example}, checkDraft, goalChange, suggestEnd`. Card vắng mặt là bình thường. Lệnh đổi goal phải gắn bằng chứng trong chính lời learner yêu cầu dài hạn. Chỉ hiện card lúc audio bắt đầu. Không parse câu nói thành card, không phát âm JSON. Validate theo mode, enum, giới hạn độ dài, ID, source, ngôn ngữ và escape text khi hiển thị. Bỏ trường tùy chọn hỏng nếu lời đáp vẫn hợp lệ. Không ghi lệnh ngoài whitelist từ nội dung learner.

Prompt gồm phần chung ngắn + một đoạn hành vi theo mode + goal/focus, một quan sát đáng ôn, ngữ cảnh gần có giới hạn. Bắt đầu với vài lượt gần nhất và một ghi chú ngắn về chủ đề/vai của **phiên hiện tại**. Dùng dữ kiện đã lưu của phiên cho summary, chọn trích đoạn đại diện và check đã giải quyết khi phiên dài. Không nạp toàn bộ lịch sử hoặc thêm một call chỉ để tạo card, chọn bài, nén từng lượt hay đánh giá level. Duy trì prefix ổn định và đo cache hit nếu provider trả số liệu; không cache thông tin cá nhân giữa các tài khoản. Khi kết thúc, tối đa một lần sinh summary + quan sát hồ sơ từ bằng chứng, có thể bỏ call nếu quá ít dữ kiện. Core đếm check, quyết định transition và phục vụ history/search.

**Audio và lỗi.** Tại AI API, thêm STT nội bộ và đường trả WAV đồng bộ dùng bộ tổng hợp hiện hữu trong [tts.py](../services/ai-generation/app/tts.py), với admission, deadline, service token, provider quota/cooldown và emergency stop. Chỉ thêm ngôn ngữ/tốc độ trong nhánh Voice khi đã chứng minh provider hỗ trợ. Không chuyển key vào Core trong cấu hình tách dịch vụ. Không đưa bytes vào job SQLite/Rabbit, cache Web Audio chung, S3, log, trace, localStorage hoặc backup. Kiểm cả buffer/spool HTTP của proxy và multipart, trả `Cache-Control: private, no-store`, dừng track, revoke URL, hủy request và thu hồi RAM khi unmount. Dùng policy trace metadata-only kể cả khi bật ghi nội dung ở module khác. Cập nhật mô tả mic, bên nhận, transcript và xóa dữ liệu trong [chính sách](../src/main/resources/static/policies.html) theo cấu hình đã xác minh.

STT không rõ thì ưu tiên hiểu theo ngữ cảnh, cho người học nói lại khi thực sự cần. TTS thất bại thì giữ draft là chưa phát, không mở check hay ghi nhận là lời đã nghe. Nếu còn buffer, thử lại việc **phát cục bộ**. Nếu mất buffer, bỏ check; không tổng hợp lại để giả làm replay. Nếu kết quả provider chưa rõ thì trả trạng thái kỹ thuật, cho phép đóng phiên hoặc chuyển sang lượt mới hợp lệ; không tự lặp paid call. Nếu provider không đáp ứng hai ngôn ngữ/quyền riêng tư, giữ tính năng chưa phát hành. Chế độ manual dùng được để kiểm tra độc lập trong lúc hiệu chỉnh auto, nhưng sprint 1 chỉ đạt đủ khi cả hai đạt.

## Dữ liệu và tính nhất quán

Chỉ thêm phần dữ liệu cần cho sprint đang làm bằng Flyway tiến tới trong Core. Kiểm số version trống khi viết migration, kiểm cả migration Java, grants cho runtime và PostgreSQL thực. Không đổi các bản đã áp dụng. [Runbook quyền DB](aurora-production-databases.md)

| Dữ liệu đề xuất | Trường tối thiểu và quy tắc |
|---|---|
| Profile Teacher | Một hàng theo `user_id`, goal + revision, trạng thái onboarding, kỹ năng/chủ đề đang luyện, strengths/weaknesses/review/next focus ngắn, bốn enum mặc định Unassessed. Hai mode đọc/ghi theo bằng chứng phù hợp. |
| Session | ID, owner, mode, chủ đề/bối cảnh, kỹ năng đã luyện, thời điểm mở/đóng, lastSeen, lý do đóng, trạng thái/phiên bản, current turn, summary/status, quan sát có ref, dấu đã áp dụng profile. Tách vòng đời phiên khỏi trạng thái tạo summary. |
| Turn | ID, session, thứ tự duy nhất, role Teacher/Learner, text, trạng thái STT/phát, request ID và trạng thái thao tác. Lưu lượt đã nhận ngay; draft chưa phát đủ được đánh dấu, không dùng làm bằng chứng nghe hoặc bịa phần đã nói. Không có trường audio. |
| Listening Check | ID, source Teacher turn duy nhất, loại, câu hỏi/lựa chọn/khóa riêng và trích đoạn căn cứ, quyết định submit/skip, câu trả lời nếu có, outcome, feedback, request/version. Các bộ đếm lấy từ kết quả cuối. |
| Lịch sử level | Owner, skill, mức cũ/mới, thời điểm, lý do ngắn, ID phiên/lượt/check chứng minh. Chỉ ghi khi thực sự đổi mức, unique theo phiên áp dụng và kỹ năng. FK cascade đúng chuỗi sở hữu. |

1. Mọi ghi lấy owner từ principal, kiểm parent/child, trạng thái và phiên bản. Dùng mẫu [receipt](../src/main/java/com/dictalab/scenario/ScenarioData.java) và [goal version](../src/main/java/com/dictalab/scenario/ScenarioGoalService.java). Cùng request ID + cùng nội dung trả lại trạng thái đã ghi; khác nội dung trả conflict. Claim trước provider I/O, nhả transaction, ghi kết quả bằng compare-and-set. Core giữ khóa thao tác logic vì gateway hiện sinh request UUID mới cho mỗi lần gọi. Không giữ DB lock trong khi chờ AI.
2. Đóng phiên qua một cập nhật có điều kiện. End gửi từ client là best effort. Core quét heartbeat hết hạn, ghi lý do disconnect; khi trở lại tạo phiên mới, không phục hồi session cũ. Ngưỡng liveness có khoảng đệm cho browser background, không căn cứ vào im lặng của learner. Kết quả đến muộn không mở lại mic, thêm lượt hoặc ghi profile lần hai. Summary lỗi thì vẫn xem được phần đã lưu, đếm thật, thông báo thiếu dữ liệu. Không tự gửi lại trạng thái UNKNOWN.
3. Một lần hoàn tất summary sẽ cập nhật quan sát và lịch sử trong transaction của owner; đánh dấu theo ID phiên để retry an toàn. Với các phiên kết thúc gần nhau, dùng thứ tự đóng/phiên bản để cập nhật focus, chống ghi đè quan sát mới bằng kết quả đến trễ. Summary không cập nhật goal. UI và lệnh thoại cùng kiểm revision, giữ sửa đổi mới hơn nếu có xung đột. Sau khi xóa account, callback cũ không được tạo lại dữ liệu.
4. **Giả định thực thi mức kỹ năng:** lần đầu từ Unassessed cũng là đổi mức. Cần ít nhất hai phiên đã đóng trong hai tình huống có nội dung khác nhau, cùng cho thấy mức tương ứng của chính kỹ năng đó, có ref kiểm được và lý do ngắn. Đổi tên chủ đề không tạo bối cảnh mới. Listening dùng câu trả lời nghe hoặc phản ứng thể hiện hiểu đúng; Speaking dùng cách diễn đạt; Interaction dùng trao đổi/hỏi tiếp; Foundation dùng từ/ngữ pháp. Khi bằng chứng mâu thuẫn, STT mơ hồ, chỉ có replay/skip, vắng học hoặc một sự kiện đơn lẻ thì giữ nguyên. Không tính điểm, không viết lý do cho mỗi buổi nếu mức giữ nguyên. Bằng chứng cũ đã dùng không tự kích hoạt lần đổi tiếp theo.
5. History truy vấn theo owner và phiên đã đóng trước, rồi lọc và tìm kiếm tham số hóa theo topic/summary hoặc `EXISTS` trên transcript. Escape ký tự wildcard của truy vấn literal, giới hạn độ dài và kích thước trang. Sắp `ended_at DESC, id DESC`, cursor cùng thứ tự để không trùng/mất hàng khi có phiên mới. Thêm index theo owner/thời gian khi triển khai. Không truy vấn trực tiếp DB Progress.

## Ba sprint có thể nghiệm thu độc lập

Mục tiêu khoảng ba ngày mỗi sprint khi provider và môi trường đã sẵn sàng. Đây là ước lượng để sắp việc. Nếu phép thử Voice chưa đạt, báo rõ khả năng nào còn thiếu trước khi ước lượng lại.

| Sprint và phụ thuộc | Thứ tự triển khai, kết quả demo | Kiểm thử và điều kiện hoàn tất | Model cho coding agent |
|---|---|---|---|
| **1 · Một buổi đối thoại có thể kết thúc.** Không phụ thuộc sprint khác. | (1) Thử ngay trên browser/provider được phép: quyền mic, Anh/Việt/xen tiếng, auto/manual, WAV phát hết, khả năng giữ bytes, giọng Việt, độ trễ và retention. (2) Session, turn, profile tối thiểu và cập nhật goal qua giọng; cờ Voice riêng mặc định tắt. (3) Web hai mode, onboarding bỏ qua, role-play, prompt ngắn, khóa mic hai phía. (4) Đóng/mất mạng, transcript đã chấp nhận và bản kết quả tối thiểu sau đóng. Demo Teacher/Free nói qua lại, thoát rồi vào ID mới. | A01–A07, A13 và A17 phần Voice. JS giả lập: chưa có speech, khoảng ngừng giữa câu, manual gửi một lần, zero capture/upload khi AI nói, callback phát muộn, từ chối mic. Core: owner/CSRF, duplicate start/turn/end, end trong TTS, đóng tab không gửi End. QA nghe thật hai mode, tai nghe/loa, desktop và trình duyệt mobile thuộc phạm vi. Chưa đủ bộ fixture và phép nghe thật thì chưa bật. | **Sol High** cho STT/TTS, khóa lượt và đóng phiên; **Sol Medium** cho UI mode, prompt, schema và fixture. **Astra High** chỉ khi phải đổi transport sau phép đo. |
| **2 · Nghe, trả lời và được giải thích trong hội thoại.** Cần source turn bất biến + ACK phát hết + audio tạm từ S1. | (1) Check draft/ACK/resolve, source và DTO riêng. (2) Replay nhiều lần, MCQ, short answer chấm ý, feedback và auto-resume. (3) Card đúng lúc giải thích ở cả hai mode. (4) Summary dựa trên transcript đã đóng và count của Core. Demo một check hoàn chỉnh, một Skip, một câu hỏi từ vựng và kết quả cuối buổi. | A08–A14, A17. JS + API: byte/hash và turn ID trùng bản gốc sau nhiều replay, không phát sinh fetch/TTS, seek/error/cancel không mở check, khóa mic khi replay, không transcript/khóa trong response/DOM/ARIA. Tiếng Việt đúng tương đương, thiếu ý chính, sai ý; submit/skip đồng thời, lỗi grader, End khi đang chấm. Card hiện cùng lượt phát và biến mất đúng lúc. Nghe trực tiếp một mẫu xác nhận chi tiết câu hỏi/câu trả lời có trong audio. | **Sol High** cho ranh giới playback/check, chấm ý và race. **Sol Medium** cho card, MCQ, feedback, summary view và test fixture. |
| **3 · Tiếp nối và xem lại việc học.** Cần summary, ref phiên/lượt, check từ S2 và revision goal từ S1. | (1) Lưu quan sát sau phiên, áp dụng điều kiện đổi mức và ghi history trong cùng transaction. (2) Đồng bộ goal trên Progress và qua voice. (3) Learning History có search/filter/cursor và trang chi tiết. (4) E2E, privacy, regression và đo chi phí/latency. Demo ba phiên: hai bối cảnh hỗ trợ một thay đổi có lý do, buổi còn lại không đủ chứng cứ để đổi thêm. | A01, A07, A13–A17. PostgreSQL: hai submit/close, summary đến sai thứ tự, xóa account khi AI đang chạy, cascade, khóa owner và pagination cùng timestamp. E2E: đổi topic/goal, quay lại sau nghỉ, UI không sửa level, tìm nội dung trang sau, chạy bằng bàn phím. Kiểm audio không còn sau End kể cả SQLite/spool/cache/log và API. Hồi quy Scenario, Room, History, bài cũ cùng migration/grants. | **Sol Medium** cho trang History/Progress, SQL lọc và test hồi quy. **Sol High** cho concurrency/profile, multi-session E2E, privacy; **Astra High** chỉ rà lại dependency khi điều kiện nền thay đổi. |

### Kiểm thử và bằng chứng bàn giao

* Chạy các Node test hiện hữu ghi trong [audit](AI_TEACHER_REPO_AUDIT.md) và `node --test src/test/js/history.test.cjs`; bổ sung test cho các chuyển trạng thái mới ngay sprint tương ứng. Với Core, dùng `mvn "-Dtest=ScenarioIntegrationTest,ScenarioEngineIntegrationTest,HistoryIntegrationTest,ConversationAccessIntegrationTest" test` làm nhóm hồi quy, cộng các test Teacher mới. Chạy [PostgreSQL Testcontainers](../src/test/java/com/dictalab/scenario/ScenarioMigrationIntegrationTest.java) cho migration/cạnh tranh thật. Với AI API, từ thư mục dịch vụ chạy `python -m pytest tests/test_text_gateway.py tests/test_tts_providers.py` và test STT/ephemeral TTS mới.
* QA browser/API local dùng QA14 theo [launcher](local-development.md) và hướng dẫn repo, đăng xuất phiên QA tạm khi xong. Kiểm HTTP cache, browser storage, log/trace, DB/ledger sau đóng. Chỉ ghi bằng chứng test tổng hợp/đã khử định danh; không đưa key, audio hoặc transcript thật vào báo cáo. Dùng hai principal tổng hợp trong integration test quyền sở hữu.
* Ghi riêng cho STT, model và TTS: thời gian từ cuối lượt tới tiếng đầu tiên, p50/p95 và số mẫu; HTTP attempts, logical calls, token vào/ra/cache nếu có. Phân biệt im lặng suy nghĩ với chờ provider. So sánh lượt thường, có card, replay nhiều lần và short answer. Replay/MCQ/Skip không được thêm call; card không tăng số call so với lượt thường. Chưa có SLA được duyệt, lưu kết quả cùng thiết bị/model/cấu hình để quyết định phát hành.
* Điều kiện giữ cờ tắt gồm STT không giữ nguyên ý/ngôn ngữ, TTS không giải thích tiếng Việt, mic nhận trong lượt AI, không phân biệt phát hết với hủy, không giữ được chính audio cho replay, hoặc không xác minh được quyền riêng tư của đường Voice. Mock đủ để phát triển độc lập; ghi rõ phần chưa nghiệm thu tích hợp. Giữ các release gate hiện có, quota/cooldown của provider, emergency stop và policy tắt application usage limits.
