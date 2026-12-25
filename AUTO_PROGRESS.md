# LANE AUTO PROGRESS

STATUS=IN_PROGRESS
ACTIVE_AGENT=CLAUDE
BRANCH=lane/adas-only
SOURCE_SHA=87707f8

Completed:
- Bỏ bản đồ, chỉ đường, trạm sạc, thời tiết, kẹt xe, thẻ nhạc, màn hình Android Auto, Worker, bộ chạy AI tự động.
- comma.ai tắt thì không nạp; nạp hỏng hoặc hỏng giữa chừng thì YOLOX vẫn chạy. Bản nhẹ có thể chạy CPU.
- Khoảng cách hiện cả khi chỉ chạy YOLOX.
- Tách MainActivity.kt thành Runner.kt, LaneUi.kt, MainActivity.kt.
- Thêm CoreTest: đo khoảng cách, cảnh báo, theo dõi hộp, comma.ai hỏng.
- BoxLink: gửi hình và cảnh báo sang ô LANE trên EVLauncher 0.5.0, ghép bằng mã 6 số. Có BoxLinkTest.
- Cảnh báo đỏ tính theo thời gian, không chậm đi khi app chạy nền.
- Hình cam Wi-Fi trễ thấp (R1.0, R2.0): đầu ra bộ giải mã có luồng chờ riêng, SPS báo không sắp xếp lại khung, AI chậm không
  làm khựng hình, tắt Wi-Fi tiết kiệm pin, tự xin lại luồng khi hình dồn quá 0,4 s (TCP). Số đo trễ nằm ở dòng Trạng thái
  hoạt động và nhật ký kết nối cam. Có LiveVideoTest.
- Giao diện điện thoại mới theo bản mô phỏng tối giản đã duyệt: Kit.kt (nút, chữ, chuyển động), Drive.kt (màn lái), Screens.kt (cài đặt,
  Nâng cao, ghép box, xem lại, lần đầu mở app), FitPage.kt (kéo vạch, Tự căn), LaneApp.kt (điều hướng, hộp thoại), AndroidHost.kt (phần Android).
  Lớp vẽ của comma.ai giữ như cũ. Ảnh gửi sang box và ảnh xem lại cảnh báo vẫn vẽ đủ chữ như cũ (HudRenderer.drawLabels). Có LaneUiTest.
- Số khoảng cách: xe chỉ comma.ai thấy phải đo ổn định 0,7 s và dưới 100 m mới hiện; YOLOX thấy thì hiện ngay. Luật cảnh báo không đổi.
- Android 17 (targetSdk 37): khai và xin quyền ACCESS_LOCAL_NETWORK; thiếu thì cam Wi-Fi hết giờ và box không nối vào được. Chưa có quyền thì màn lái nói rõ, có nút Cho phép.

Pending:
- Đo trễ thật với 70mai: quay đồng hồ bấm giờ, chụp chung đồng hồ và màn hình LANE. Mục tiêu 0,5 s, CHƯA ĐO.

BUILD=xem GitHub Actions "Build LANE"
DEVICE_TEST=NOT TESTED
VEHICLE_TEST=NOT TESTED
