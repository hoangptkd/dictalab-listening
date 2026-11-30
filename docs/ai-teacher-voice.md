# AI Teacher trên web

AI Teacher và Free Conversation dùng chung một phiên thoại theo lượt tại /ai-teacher. Hồ sơ và transcript đã đóng nằm trong Core. Gemini đã cấu hình trong DictaLab nhận dạng giọng nói và tạo phản hồi có cấu trúc. Cartesia tạo WAV. Listening Check phát lại buffer của chính lượt Teacher đã nghe. Lượt thường gọi nhận dạng, sinh lời đáp và tổng hợp giọng mỗi bước một lần. Replay, MCQ và Skip xử lý tại trình duyệt hoặc Core. Short Answer có một lần gọi chấm ý. Tổng kết và quan sát hồ sơ dùng chung một lần gọi khi phiên có bằng chứng.

Tổng kết dùng dẫn chứng từ lời đã nhận, âm thanh đã phát trọn hoặc câu hỏi nghe đã xử lý. Với Short Answer, Gemini đối chiếu từng ý với căn cứ của câu hỏi. Core tính kết quả từ các ý được chấm và giữ đáp án tham chiếu của đề mới. Nếu câu hỏi yêu cầu cả nơi đến và giờ đi, trả lời đúng một ý được tính đúng một phần. Câu trả lời tiếng Việt và yêu cầu giải thích bằng tiếng Việt đều hợp lệ.

Trong AI Teacher, mục tiêu hiện tại định hướng câu mở đầu. Chủ đề của Free Conversation dùng cho buổi hiện tại. Trang Tiến trình cho phép xem hoặc sửa mục tiêu và mở lại hai buổi làm bằng chứng cho mỗi lần đổi mức. Khi nhận dạng được một yêu cầu đổi mục tiêu dài hạn rõ ràng qua giọng, Core dùng lời học viên để cập nhật cùng trường mục tiêu và kiểm phiên bản trước khi lưu.

Chọn chốt lượt thủ công ngay ở sảnh nếu cần thời gian suy nghĩ hoặc nói nhỏ. Khi lời giải thích đã phát trọn, thẻ từ vựng liên quan còn hiện trong lượt nói kế tiếp để học viên có thể tự đặt câu. Trong pha Listening Check, giao diện chỉ hiện điều khiển của câu hỏi nghe.

## Chọn giọng trên web

AI Teacher và Free Conversation dùng chung mục chọn giọng tiếng Anh. Mặc định, mỗi buổi mới chuyển sang một giọng khác, xen kẽ giọng Mỹ và Anh. Học viên có thể chọn một giọng cố định. Trình duyệt ghi nhớ lựa chọn trên thiết bị và dùng cùng giọng cho các lượt tiếng Anh trong buổi. Các lượt giải thích tiếng Việt dùng Ngoc.

Nút **Nghe thử** phát một đoạn MP3 có sẵn. Cả tám giọng đọc cùng một câu để dễ so sánh. Đổi lựa chọn, rời màn hình hoặc bắt đầu buổi sẽ dừng đoạn mẫu. Khi chuẩn bị phát hành với chế độ toàn bộ audio trên S3, xuất bản tám tệp từ `src/main/resources/static/audio/teacher-voices/` qua quy trình S3 hiện có và xác nhận từng đường dẫn `/audio/teacher-voices/<tên-giọng>.mp3` phát được trước khi bật tính năng. [Cấu hình audio trên S3](s3-audio.md)

## Thử nghiệm Free Conversation với Gemini Live

Thử nghiệm dùng Gemini 3.8 Live trên registry Gemini riêng của AI API. Bật `DICTALAB_TEACHER_LIVE_ENABLED=true` ở Core và `DICTALAB_AI_TEACHER_LIVE_ENABLED=true` ở AI API trên local. Hai cờ mặc định tắt. Sau Flyway V59, mỗi buổi ghi đường thoại đã chọn. Phiên có từ trước dùng đường theo từng bước.

Ở Free Conversation, chọn đường theo từng bước hoặc Gemini Live trước khi bắt đầu. Cả hai dùng cùng mic, điều khiển chốt lượt, trang lịch sử và đường kết thúc buổi. Với Live, AI API mở một WebSocket Gemini cho mỗi lượt và gửi ngữ cảnh gần. Trình duyệt nhận PCM theo từng phần qua Core. Mic chỉ mở sau khi đoạn phát kết thúc và Core nhận xác nhận. Core lưu transcript khi provider hoàn thành lượt. Phiên Live dùng giọng của Gemini và chưa có Knowledge Card.

Để so hai đường, dùng cùng chủ đề và WAV, đo từ lúc gửi lượt đến lúc Web Audio bắt đầu phát, rồi đo thêm thời điểm mic mở lại. Ghi riêng nội dung phản hồi, thời lượng lời nói và tổng số lượt cần gửi lại. TTS và Listening Check của AI Teacher dùng quy trình hiện tại.

## Cấu hình thử nghiệm

Mặc định tính năng tắt. Áp dụng Flyway V57/V58 qua quy trình owner tại môi trường cần thử, sau khi kiểm tra đúng checkout và schema. Core vẫn dùng cờ tắt hạn mức ứng dụng theo chính sách repo. AI emergency stop, xác thực, CSRF, cooldown provider và kiểm tra quyền dữ liệu vẫn có hiệu lực.

- Core có DICTALAB_TEACHER_ENABLED=true và text provider/model khớp registry của AI API. Kiểm tra DICTALAB_AI_TEXT_PROVIDER, DICTALAB_AI_TEXT_MODEL và service token đã cấu hình.
- AI API có DICTALAB_AI_TEXT_GATEWAY_ENABLED=true, DICTALAB_AI_TEACHER_SPEECH_ENABLED=true trong cấu hình riêng. Kiểm tra model và nguồn Gemini đang dùng nhận được audio inline. Voice dùng cùng registry của AI API và gửi đến máy chủ Google Gemini. Đường dẫn tương thích giao thức của Google có từ openai trong URL và dùng credential Gemini. Cartesia dùng cấu hình đang có với endpoint chính thức. Client cũ bỏ qua tham số `voice` sẽ nhận giọng tiếng Anh mặc định đã cấu hình.
- Chạy bằng launcher local chuẩn tại checkout đang được sử dụng cho kiểm thử. Browser/API local dùng tài khoản Scenario Local QA, ID 14. Đăng xuất phiên QA tạm khi xong. Quy trình chạy và tài khoản được mô tả trong [hướng dẫn local](local-development.md).

## Kiểm thử phát hành

Dùng ba tài liệu [phạm vi](AI_TEACHER_SCOPE.md), [khảo sát](AI_TEACHER_REPO_AUDIT.md) và [kế hoạch](AI_TEACHER_IMPLEMENTATION_PLAN.md) làm kịch bản. Mock xác nhận chuyển lượt và dữ liệu. Nghe trực tiếp bằng Chrome desktop và trình duyệt mobile để xác nhận quyền mic, khoảng ngừng khi nghĩ, chế độ thủ công, lời Anh/Việt/xen ngôn ngữ, độ trễ từ cuối lượt đến tiếng đầu, replay đúng audio, feedback tự tiếp tục và việc đóng phiên khi mạng đứt.

Đường Voice chuyển WAV trong bộ nhớ và có no-store. Trước khi bật cho người học thật, xác nhận proxy không spool/cache audio và chính sách xử lý/lưu giữ của provider cho đúng project đang dùng. Cartesia mô tả hành vi không giữ input/output khi đã bật Zero Data Retention trên tài khoản. Kiểm tra chính thiết lập đó. [Cartesia DPA](https://www.cartesia.ai/legal/dpa) · [Điều khoản dữ liệu Gemini API trả phí](https://aistudio.google.com/docs/terms#data-use-paid)

## Kiểm thử hồi quy

~~~powershell
node --test src/test/js/teacher.test.cjs
mvn "-Dtest=TeacherVoiceIntegrationTest,TeacherProfileHistoryIntegrationTest" test
mvn -Preliability "-Dtest=TeacherVoiceIntegrationTest,TeacherProfileHistoryIntegrationTest,ScenarioMigrationIntegrationTest" test
python -m pytest -q services/ai-generation/tests/test_teacher_speech.py services/ai-generation/tests/test_text_gateway.py services/ai-generation/tests/test_tts_providers.py services/ai-generation/tests/test_observability.py
~~~

Phép thử provider dùng registry Gemini hiện có và mẫu câu tổng hợp tiếng Anh, tiếng Việt. Cartesia trả WAV hợp lệ. Gemini 3.5 Flash-Lite giữ nội dung chính trong mẫu tiếng Anh, tiếng Việt giọng Ngoc và mẫu ghép hai ngôn ngữ. Mẫu ghép vẫn có từ tiếng Việt bị nhận sai. Cần đánh giá thêm bằng mic thật, câu xen hai ngôn ngữ tự nhiên và độ trễ toàn lượt trước khi bật cho người học.
