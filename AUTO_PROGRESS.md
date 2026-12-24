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

Pending:
- Đo trễ thật với 70mai: quay đồng hồ bấm giờ, chụp chung đồng hồ và màn hình LANE. Mục tiêu 0,5 s, CHƯA ĐO.

BUILD=xem GitHub Actions "Build LANE"
DEVICE_TEST=NOT TESTED
VEHICLE_TEST=NOT TESTED
