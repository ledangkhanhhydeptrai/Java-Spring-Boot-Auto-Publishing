SOCIALHUB V85 - CẤP LẠI QUYỀN THREADS

Chỉ dùng bản patch với hai source ZIP người dùng cung cấp (Backend(8), FrontEnd(6)).
Sao lưu và giải nén thư mục src vào thư mục gốc project tương ứng; không chép README vào project nếu không cần.
Backend triển khai trước Frontend. Không có migration, không chỉnh cấu hình, CI/CD, nội dung Sheet, quota hoặc thuật toán Account Pool.
Cấu hình hiện tại app.threads.long-text.reply-scope-enabled=true cần giữ nguyên.
Không xóa tài khoản đã có lịch sử.

Kiểm tra sau khi build và triển khai theo guard hiện có:
1. Tài khoản MXH > Fanpage và Threads > Cấp lại quyền trên một account hiện có.
2. Đăng nhập đúng account trên Threads; đồng ý đủ 3 quyền.
3. Callback phải trả threads=reauthorized và đúng workspace.
4. Tổng tài khoản và các social_account_id/externalAccountId trước sau phải giống nhau.
5. Thử chọn sai account hoặc từ chối permission: không thay đổi token/bản ghi.
6. Cấp lại lần lượt cho tất cả account đủ điều kiện trong pool.
7. Brand englissh well: đợi worker quét; kiểm tra 4 bài DRAFT còn lại, reply và link ghi về Sheet, không đăng lại 18 bài cũ.

V85 hiện kiểm tra quyền reply sau khi chọn account; cấp quyền một account không bảo đảm
worker luôn chọn account đó. Không thay đổi thuật toán phân bổ trong patch này.
Meta có thể yêu cầu Advanced Access để cấp quyền cho account ngoài phạm vi thử nghiệm.
Nếu token debug không xác minh được đủ quyền, patch giữ token hiện có và báo lỗi; không bỏ qua guard.

Backend: chạy mvn -Dtest=ThreadsReconnectTest test rồi mvn clean verify (Java 25).
Kiểm tra thực tế trong môi trường tạo patch: Java syntax 5/5, quyền token 7/7
bằng class ThreadsReplyGrant thật và Jackson từ JAR V85. JUnit chưa chạy vì không có Maven/JDK25.
