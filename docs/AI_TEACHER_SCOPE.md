# DictaLab AI English Teacher — phạm vi và nghiệm thu

Nguồn nghiệp vụ là toàn bộ handoff của chủ sản phẩm ngày 28/11/2026. Đối tượng là người Việt trưởng thành đã có một phần nền tảng tiếng Anh, muốn nghe hiểu, diễn đạt và tương tác tốt hơn trong đời sống và công việc. Thành công của một buổi là học viên có nhiều cơ hội nói, nhận được trợ giúp hữu ích và có thể xem lại điều thực sự đã luyện.

## Hai hành trình

| | AI Teacher | Free Conversation |
|---|---|---|
| Vào buổi | Dùng mục tiêu hiện tại và hồ sơ để mở đầu bằng một câu hội thoại. Người mới được làm quen ngắn và có thể bỏ qua. | Chọn Daily Life, Work, Travel, Job Interview hoặc tự nêu chủ đề. |
| Trong buổi | AI hỏi ngắn, theo ý học viên, có thể lồng một điểm cần ôn. Sửa chọn lọc ở điểm dừng. Listening Check khi có lý do nghe hiểu. | Trò chuyện tự nhiên. Chỉ giải thích khi học viên hỏi. Không chủ động sửa vặt, kiểm tra nghe hoặc chuyển sang giảng bài. |
| Role-play | Là hoạt động trong mode. Giữ vai, có thể tạm ra vai giúp người học rồi quay lại. | Giữ vai, không tự ngắt để dạy. Trả lời khi người học chủ động xin trợ giúp. |
| Đóng buổi | Học viên kết thúc bất kỳ lúc nào hoặc tiếp tục khi giáo viên đề nghị kết thúc. Xem summary, transcript và tiến trình dựa trên bằng chứng. | Học viên kết thúc bất kỳ lúc nào. Xem transcript và góp ý ngắn nếu có căn cứ. |

## Acceptance criteria

Mỗi hàng là một kịch bản có thể kiểm tra bằng fixture hoặc người nghe thật. Các ngoại lệ do provider và các bước kiểm thử được xác định trong [kế hoạch](AI_TEACHER_IMPLEMENTATION_PLAN.md).

| ID | Given — điều kiện | When — hành động | Then — kết quả quan sát được |
|---|---|---|---|
| A01 | Hồ sơ mới, hoặc học viên trở lại sau thời gian dài | Bắt đầu Teacher | Đi thẳng vào đối thoại, không màn xem trước/xác nhận, không ép ôn bài trước. Lần đầu có thể bỏ qua làm quen. Quay lại dùng hồ sơ hiện có, không thi lại vì thời gian nghỉ. |
| A02 | AI chuẩn bị hoặc đang phát tiếng, kể cả đoạn cuối | Người học nói, bấm phím mic hoặc đổi tab rồi quay lại | Không nhận, đệm hoặc gửi lượt learner. Audio chạy đến hết. Học viên vẫn có thể kết thúc phiên. Chỉ mở lượt mới sau phát xong, khi không có check. |
| A03 | Mic mở ở chế độ tự động | Người học dừng để nghĩ giữa một câu, nói tiếp rồi thực sự kết thúc ý | Khoảng ngừng suy nghĩ trong mẫu kiểm thử không gửi câu dang dở. Ở chế độ thủ công, im lặng không chốt lượt, “Tôi đã nói xong” gửi đúng một lần. |
| A04 | Learner bí, nói ý bằng tiếng Việt hoặc chưa hiểu phần giải thích | AI phản hồi | Đợi phù hợp, ưu tiên gợi từ/cụm/cấu trúc, rồi câu mẫu ngắn nếu còn bí. Chuyển ý sang tiếng Anh tự nhiên, giải thích ngắn bằng tiếng Việt khi cần rồi quay về tiếng Anh. Không phê bình hay bắt lặp. Ưu tiên suy theo ngữ cảnh, chỉ hỏi lại khi không thể tiếp tục hợp lý. |
| A05 | Learner nhiều lượt trả lời tốt, hoặc thường trả lời ngắn | Teacher tiếp tục | Khi phù hợp, tăng nhẹ độ khó câu hỏi hoặc hỏi tiếp để người học mở rộng ý. Giữ lượt AI ngắn, để learner nói nhiều. Không bắt nói dài, không đọc nhanh hơn. Yêu cầu chậm lại dùng tốc độ đã kiểm chứng hoặc câu ngắn/ngắt rõ. |
| A06 | Có lỗi quan trọng và một cách nói hiểu được nhưng chưa tự nhiên | Đến điểm dừng tự nhiên | Teacher có thể chọn 1–2 lỗi quan trọng, không ép luyện lại. Cách nói chưa tự nhiên để cuối buổi. Không tạo tiết giảng vì lỗi lặp hay thay phương pháp vì “plateau”. Free không tự sửa giữa chừng. Role-play theo đúng hai mode. |
| A07 | Learner đang theo mục tiêu công việc | Nói “giờ nói về du lịch”, hỏi nghĩa từ, xin thử câu khó hơn, rồi ở lượt khác nói rõ “từ nay tôi muốn tập phỏng vấn” | Ba yêu cầu đầu chỉ tác động hội thoại. Yêu cầu cuối cập nhật ngay mục tiêu dài hạn duy nhất, không hỏi lại. Sửa từ UI tác động cùng trường. Lần sau tiếp tục mục tiêu chính, có thể lồng một điểm yếu hoặc kiến thức cũ. |
| A08 | Teacher vừa phát trọn một lượt tiếng Anh phù hợp | Có lý do kiểm tra nghe và đoạn vừa phát còn replay được | Sau khi âm cuối kết thúc mới mở check. Mic khóa. Câu hỏi dựa trên chi tiết có trong đúng lượt vừa phát. Replay phát cùng đoạn, không giới hạn, không gọi AI/TTS lần nữa, không trừ điểm. Audio lỗi hoặc chỉ phát một phần thì không mở check. |
| A09 | Check đang mở | Quan sát UI, dùng bàn phím/trình đọc màn hình, xem dữ liệu check, nói vào mic | Chỉ có câu hỏi, lựa chọn hoặc ô trả lời ngắn tiếng Việt, Replay, Submit, Skip. Không lộ transcript Anh, đáp án hoặc gợi ý tiết lộ đáp án trước khi giải quyết. Mic không nhận đáp án. Không có nút xem lại lời vừa nói. |
| A10 | MCQ hoặc Short Answer hỏi cả nơi và giờ | Chọn đáp án, diễn đạt đúng bằng từ Việt khác, chỉ đúng địa điểm, hoặc sai ý | MCQ đúng/sai. Short Answer lần lượt Correct, Partial, Incorrect theo ý được hỏi. Phản hồi/đáp án và giải thích tiếng Việt thật ngắn, tự trở lại đối thoại, không nút Continue. Một câu sai không sinh check mới hoặc tự đổi kế hoạch. |
| A11 | Có check đang mở | Skip hoặc gửi trùng trong lúc đang phát lại | Dừng replay khi giải quyết, chỉ có một kết quả. Skip tiếp tục ngay, không tính sai. Summary đếm riêng Correct/Partial/Incorrect, có thể hiển thị Skip riêng. Không quy đổi thành level. |
| A12 | Ở một trong hai mode | Learner hỏi từ vựng/ngữ pháp | Trong chính lượt AI giải thích bằng tiếng, hiện một card ngắn gồm từ/cấu trúc, nghĩa/giải thích và ví dụ phù hợp. Lượt trò chuyện thường không có card. Card không mở bài học hoặc lưu vào sổ từ. |
| A13 | Phiên có các lượt đã xác nhận, hoặc mất mạng sớm | End, đóng tab, mất kết nối hoặc các tín hiệu đến trùng nhau | Chỉ đóng một lần. Giữ phần transcript Teacher/Learner theo thứ tự và đánh dấu phần thiếu khi cần. STT có thể nhận sai. Mở lại tạo ID mới, giữ hồ sơ và lịch sử. Không khôi phục audio hoặc vai cũ. |
| A14 | Phiên đã đóng | Xem kết quả Teacher | Có điểm làm tốt có dẫn chứng, 1–2 điều cần cải thiện/cách nói tự nhiên hơn khi có bằng chứng, kiến thức đáng nhớ, next focus và số đếm check. Thiếu dữ liệu thì nói rõ. Không chế lời thoại, thành tích hay đánh giá phát âm. |
| A15 | Hồ sơ mặc định bốn kỹ năng đều Unassessed | Kết thúc các buổi | Cập nhật quan sát/tổng kết sau mỗi buổi theo dữ kiện. Chỉ đổi mức khi có bằng chứng lặp qua nhiều buổi và tình huống. Mỗi thay đổi có mức trước/sau, thời điểm và lý do. Một đáp án, yêu cầu tăng khó hoặc nghỉ dài không làm lên/xuống mức. Learner chỉ sửa được mục tiêu. |
| A16 | Tài khoản có lịch sử nhiều trang | Lọc thời gian/chủ đề/kỹ năng, tìm nội dung, mở một phiên, rồi mở Progress | Kết quả mới nhất trước, lọc trên toàn bộ lịch sử của chủ tài khoản. Chi tiết có summary và transcript sau phiên. Progress có mục tiêu chỉnh được, bốn mức hiện tại và lịch sử thay đổi có lý do. Không có nút phát audio sau buổi. |
| A17 | Có hai chủ tài khoản, một phiên đang mở và một phiên đã đóng | Truy cập chi tiết, audio tạm, check, profile hoặc gửi lại mutation | Kiểm tra chủ sở hữu và CSRF, không lộ dữ liệu người khác. Live chỉ hiện trạng thái Voice, card/check đúng lúc và điều khiển cần dùng. Transcript đầy đủ chỉ trả sau phiên. Giữ khả năng dùng bàn phím và thông báo trạng thái cho trình đọc màn hình. |

## Hồ sơ và giới hạn

Bốn kỹ năng là **Listening Comprehension, Speaking Expression, Conversation Interaction, Language Foundation**. Giá trị cho từng kỹ năng là **Unassessed, Beginner, Developing, Independent, Confident**. Hồ sơ chỉ cần một mục tiêu dài hạn, kỹ năng/chủ đề đang luyện, điểm mạnh/yếu khái quát, kiến thức cần ôn và next focus. Các mức là ước tính định hướng.

Ngoài phạm vi gồm chấm âm vị, giọng hoặc fluency giả từ STT, chứng chỉ CEFR, thuật toán mastery, đồ thị cải thiện theo buổi, tùy chỉnh tần suất sửa lỗi/tăng khó, plateau analytics, A/B sư phạm, bộ đánh giá quy mô lớn, policy engine hoặc HSM phức tạp. Không có mode role-play riêng, mục tiêu song song, placement test, sửa level thủ công, timebox sư phạm hay giáo án cứng. Không có barge-in, live transcript, khôi phục phiên audio, audio dài hạn, tìm kiếm vector, Notebook, Phrasebook, Flashcard hoặc spaced repetition. Các chức năng Dictation, Scenario và Vocabulary đang có giữ hợp đồng riêng.
