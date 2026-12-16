CHU KỲ KIỂM THỬ AUTO RUNNER (ngắn). Người dùng chưa nghiệm thu R18: TUYỆT ĐỐI KHÔNG sửa, tạo hay xóa
bất kỳ file nào được git theo dõi, không commit, không build APK mới.

Việc cần làm:
1. Đọc AGENTS.md, AUTO_PROGRESS.md (mục cuối), HANDOFF_R18.0.md và ghi chú bàn giao của Runner.
2. Chạy `git status --short --untracked-files=no` và `git log --oneline -3`.
3. Kiểm tra emulator: `"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" devices` (nếu được phép).
4. Biên dịch và chạy test Java thuần vào thư mục tạm .autorunner/cycle-test/:
   JDK: `C:/Users/KEVIN/.jdks/jbr-17.0.14/bin` (javac/java không nằm trong PATH).
   `javac -encoding UTF-8 -d .autorunner/cycle-test android/pure/src/main/java/com/evcarhud/map3d/pure/NavEvents.java android/pure/src/main/java/com/evcarhud/map3d/pure/Lanes.java tests/pure/NavEventsTest.java tests/pure/LanesTest.java`
   rồi `java -cp .autorunner/cycle-test com.evcarhud.map3d.pure.NavEventsTest` và `... com.evcarhud.map3d.pure.LanesTest`
   (nếu lớp cần thêm file nguồn, thêm đúng file nguồn thuần Java; không sửa file).
5. Ghi báo cáo ngắn (tiếng Việt) vào `.autorunner/cycle_report_<tên AI>.md`: kết quả từng bước PASS/FAIL,
   số test, trạng thái emulator, và 3 việc tiếp theo bạn đề xuất cho R19 theo HANDOFF (chỉ đề xuất).
6. Kết thúc bằng một dòng: CYCLE-OK nếu mọi bước chạy được, CYCLE-PARTIAL kèm lý do nếu không.
