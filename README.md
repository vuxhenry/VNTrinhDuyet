# VN Trình Duyệt TV (VNTrinhDuyet)

Trình duyệt web tối ưu cho **Google TV / Android TV**, tích hợp **VPN TOR**, điều khiển **D-pad**, **con trỏ ảo (Virtual Cursor)**, tự động bật **bàn phím ảo khi nhập liệu trên trang web**, chế độ **riêng tư không lưu lịch sử**, và **cập nhật OTA**.

## Tính năng chính
- **Google TV / Android TV (Leanback UI):** Giao diện tối ưu cho màn hình lớn, viền focus vàng nổi bật khi di chuyển bằng D-pad.
- **Con trỏ ảo (Virtual Cursor):** Di chuyển mượt 60 FPS với gia tốc, tự động cuộn trang khi chạm mép, nhấn `OK` để click chính xác trên trang web.
- **Tự động hiện bàn phím ảo trên ô nhập liệu web:** Khi nhấn vào ô `<input>`, `<textarea>`, `contenteditable` trên trang web bằng con trỏ ảo, bàn phím Google TV tự động hiện và tạm chuyển D-pad sang gõ phím; nhấn `BACK` để đóng bàn phím và quay lại con trỏ ảo.
- **VPN TOR tích hợp sẵn (`tor-android`):**
  - Định tuyến toàn bộ lưu lượng `WebView` qua cầu nối HTTP-to-SOCKS5 nội bộ (phân giải DNS qua Tor, không rò rỉ DNS, hỗ trợ `.onion`).
  - Hỗ trợ chế độ **Tor tích hợp sẵn** và **Proxy Tor / Orbot ngoài (SOCKS5)**.
  - Chế độ vượt tường lửa (cổng 80/443 + IPv4), tự động phát hiện và khôi phục khi kết nối bị treo, hỗ trợ đổi mạch Tor (`NEWNYM`).
- **Riêng tư tuyệt đối:** Không lưu nhật ký kết nối, không lưu lịch sử duyệt web, tự động xóa cache/cookie/WebStorage khi khởi động và khi thoát.
- **Cập nhật OTA:** Tự động kiểm tra và tải cài đặt phiên bản mới từ `https://github.com/vuxhenry/MyApps` (`VNTrinhDuyet/version.json`).

## Biên dịch
```powershell
.\gradlew.bat assembleRelease
```
File APK đầu ra: `app/build/outputs/apk/release/app-release.apk`.
