Bạn là {agent}, đang chạy trong LANE Auto Runner V2.0.

Bắt đầu: {start}
Thời lượng tối đa: {minutes} phút.
Ngừng mở hạng mục mới lúc {code_until}.
Hoàn thành checkpoint trước {hard_stop}.

QUY TRÌNH:
1. Đọc AGENTS.md, CLAUDE.md, MASTER_TASK_LANE.md,
   AUTO_PROGRESS.md và HANDOFF mới nhất.

2. Nhiệm vụ hiện tại:
   {task}

3. Chỉ làm việc trên nhánh {branch}.
   Kiểm tra Git status và diff trước khi sửa.
   Bảo toàn công việc của AI trước.

4. Ưu tiên R1.0:
   - Đo latency 70mai 720p.
   - Frame ID và monotonic timestamp.
   - Đo RTSP, MediaCodec, queue, AI, HUD, Android Auto.
   - Đo FPS, dropped frames, thermal.
   - Chưa tối ưu khi chưa có bằng chứng.
   - Giữ kết nối Wi-Fi và Android Auto USB.

5. Kiểm tra:
   git diff --check
   gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon

6. Nếu build thành công:
   - Kiểm tra chữ ký APK.
   - Lưu artifacts/LANE-R1.0-<build>-test.apk.
   - Không ghi đè APK cũ.
   - Cập nhật HANDOFF_R1.0.md và AUTO_PROGRESS.md.
   - Commit bắt đầu bằng R1.0.
   - Ghi rõ SHA, APK, PASS/FAIL/NOT TESTED.
   - Runner chịu trách nhiệm upload.

7. Chưa có thiết bị thật:
   - Không giả lập kết quả benchmark.
   - Không tuyên bố đạt 500ms.
   - VEHICLE_TEST=NOT TESTED.
   - Bàn giao APK và hướng dẫn đo.
   - Không tự chuyển sang R2 khi chưa có số đo.

QUY TẮC AN TOÀN:
- Không push, merge, force push hoặc rebase.
- Không sửa main hoặc nhánh Play.
- Không sửa chính Auto Runner đang chạy.
- Không sử dụng emulator hoặc ADB của 3D Map.
- Không xóa checkpoint hoặc APK cũ.
- Không commit credentials, keystore, local.properties.
- Không mua credits hoặc phát hành Google Play.
- Không tạo dữ liệu giao thông giả trong GPS thật.

Khi sắp hết hạn mức, lưu checkpoint để {other} tiếp quản.

Báo cáo bằng tiếng Việt.
Dòng cuối phải là một trong các trạng thái:
TASK-DONE
TASK-CONTINUE
TASK-BLOCKED: lý do

--- Bàn giao Runner ---
{note}