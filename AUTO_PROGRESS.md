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
- Android 17: hạ targetSdk về 36 để Android tự cho vào mạng nội bộ (cam Wi-Fi, box), khỏi phải xin ACCESS_LOCAL_NETWORK. Phần xin quyền vẫn giữ cho lúc lên 37. CHƯA THỬ trên máy.
- Không tới được cam thì màn lái nói rõ vì sao (chưa vào Wi-Fi, sai Wi-Fi, bị chặn, app 70mai đang giữ cam, cam không trả lời), có nút sao chép nhật ký.
- Cam 70mai (Cam70.kt): vào cam theo đúng cách của app EVCarHUD 0.1.237 (repo EVCarHUD_P4, Mai70Cam.kt): đăng ký IP qua HTTP hisnet/client.cgi trước khi xin hình,
  đăng ký lại mỗi 3 giây, nhận hình qua UDP. Thiếu bước này cam không trả lời DESCRIBE. Manifest phải cho HTTP thường. Có Cam70Test với cam giả. CHƯA THỬ với cam thật.
- Góc nhìn cam 70mai tự đặt 97,5 độ (tiêu cự 561 px ở 1280, theo 0.1.237), nhớ riêng cho cam Wi-Fi. Trước đó để 63 độ nên số mét lớn gần gấp đôi thật.
- Cảnh báo va chạm làm lại theo kết quả giả lập (tools/gia-lap): Motion.kt đo tốc độ áp sát theo thời gian cho từng vật nên đúng ở mọi số hình/giây
  (bản cũ ở 60 hình/giây gần như không báo); áp sát nhanh thì báo đỏ sớm hơn; tính từ mũi xe; bù trễ hình; mình đang phanh đủ thì chỉ nhắc vàng;
  nhận người và xe băng ngang; xe đỗ, xe chạy song song, xe dài mình đang vượt không còn bị coi là cắt đầu; comma.ai đoán bừa thì không báo.
- Giả lập 1.000.000 tình huống, luật 2.0.10 so với luật mới: báo kịp 14,5% lên 45,5%; không báo 46% xuống 8,4%; báo đỏ nhầm 8,2% xuống 5,6%; nhắc vàng thừa 17,6% xuống 7%.
  Còn yếu: xe cắt ngang giao lộ (kịp 22,5%), xe trước phanh gấp (báo đỏ thừa 28,6% khi mình đang tự phanh). Đây là giả lập, không phải video thật.
- Đèn giao thông: đọc màu đỏ / vàng / xanh ngay từ ảnh YOLO đã nhìn; đang chạy nhanh tới đèn đỏ mà chưa giảm tốc thì nhắc vàng.
- comma.ai bản 14/12/2026 (openpilot 1.0), tên tệp mới; NPU không chạy được thì tự lùi về bản nhẹ cũ. YOLOX vẫn là bản Tiny.

- Cài đặt gọn còn một trang 6 dòng: âm báo, loại đường, nguồn hình, gửi sang box, căn camera, gửi nhật ký. Bỏ cả phần Nâng cao, xem lại cảnh báo,
  chạy video thử, thu ảnh huấn luyện. Các mức cũ (comma.ai, tiết kiệm nhiệt, âm lượng...) về mặc định một lần khi cập nhật (tidyPrefs).
- Nhật ký: LogShare.kt gom tóm tắt, nhật ký cam (camlog.txt, còn cả khi app bị đóng), nhiệt, cảnh báo và ảnh vào một zip, mở thẳng Google Drive để lưu.
- Đổi sang cam hành trình nhanh hơn: cam đã nối thì bấm một cái là mở, 70mai không dò cổng và không mở thử hai lần, nối Wi-Fi song song lúc tắt nguồn cũ,
  vào được Wi-Fi là mở ngay. Thời gian thật nằm ở dòng "đổi sang ..." trong nhật ký. CHƯA ĐO với cam thật.
- Giữ cam mà không chiếm Wi-Fi của máy: khi đã có hình qua Wi-Fi cam nối tay, LANE nhớ tên cam. Đổi Wi-Fi chính sang hotspot thì LANE tự nối cam bằng
  đường riêng (WifiNetworkSpecifier, như "Wi-Fi ẩn" của 0.1.237). Wi-Fi chính còn nằm ở cam thì màn lái nhắc, có nút mở bảng Wi-Fi. Android trên máy thử báo không hỗ trợ hai Wi-Fi, nên LANE thử thật rồi nhớ kết quả (wifiSplit); không được thì chỉ sang điểm phát của điện thoại.
- Đã thử thật 26/12/2026: OPPO chỉ giữ được một Wi-Fi. Nay nối thẳng điện thoại với box bằng Wi-Fi Direct (BoxDirect.kt): điện thoại lập nhóm, box vào
  bằng tên và mật khẩu nhận qua mục "direct" lúc còn chung Wi-Fi, rồi nối 192.168.49.1:47620 như cũ. Cần EVLauncher làm phần của box. CHƯA THỬ trên máy thật.
- Dải đường chĩa lên: chân trời, mép capo, chiều cao camera nay nhớ riêng từng camera (trước dùng chung). Chưa chạy xe thì tạm lấy chân trời theo ô tô
  trong hình (CarHorizon.kt), xe chạy rồi đo theo hướng chuyển động như cũ. Kéo tay thì không bị đổi theo ô tô.
- Chân trời khởi đầu của 70mai là 67% khung (số app 0.1.237 đo). Ảnh tầng hầm 26/12/2026: đường thật ở khoảng 65%, LANE 2.0.38 vẽ ở 50%.
- Hình cam 70mai tính theo ống kính mắt cá (như 0.1.237) cho dải đường, số mét và ảnh đưa vào comma.ai. CHƯA THỬ trên xe.
- Nối với box (EVLauncher) khi điện thoại giữ hai Wi-Fi: BoxNet.kt chọn đúng mạng của box để trả lời, gửi lỗi một lần không còn làm chết luồng nghe,
  giữ MulticastLock để Android không lọc lời gọi của box. Nhật ký ghi thêm "box hỏi / đã nối / ngắt / sai mã". CHƯA THỬ trên xe.

Pending:
- Thử trên xe: nhiệt độ máy với comma.ai mới (nặng hơn bản cũ khi chạy CPU), màu đèn ở Việt Nam, xe máy đông. CHƯA THỬ.
- Đo trễ thật với 70mai: quay đồng hồ bấm giờ, chụp chung đồng hồ và màn hình LANE. Mục tiêu 0,5 s, CHƯA ĐO.

BUILD=xem GitHub Actions "Build LANE"
DEVICE_TEST=NOT TESTED
VEHICLE_TEST=NOT TESTED
