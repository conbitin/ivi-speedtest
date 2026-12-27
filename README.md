# IVI Speedtest

Đo tốc độ mạng trên màn hình xe (Android Automotive OS 11 trở lên) và trên smartphone (Android 8 trở lên) bằng cùng một app, cùng một cách đo, rồi so sánh hai kết quả.

## So sánh hai thiết bị

1. Mở **Máy chủ** trên cả hai thiết bị và chọn cùng một địa chỉ.
2. Đo trên từng thiết bị, lần lượt, không đo cùng lúc.
3. Nhập mã 16 ký tự của thiết bị này vào mục **So sánh** của thiết bị kia. Hai thiết bị không cần chung mạng hay tài khoản.

Nên bật **Đo 3 lần, lấy trung vị**, vì mạng dao động giữa các lần đo.

## Cách đo

| Chỉ số | Cách tính |
| --- | --- |
| Tải xuống, tải lên | 6 kết nối song song trong 10 giây, bỏ 2 giây đầu, lấy số byte chia thời gian |
| Ping | Trung vị của 20 yêu cầu HTTP trên kết nối đã mở |
| Jitter | Trung bình chênh lệch giữa hai lần ping liền nhau |
| Ping khi tải | Trung vị ping trong lúc đang tải xuống hoặc tải lên |

Ở 100 Mbps cho cả hai chiều, mỗi lần đo tốn khoảng 250 MB.

## Máy chủ

Mặc định là `https://speed.cloudflare.com`. Cloudflare giới hạn số lần đo: khi test thực tế, sau 3 lần đo (khoảng 1,1 GB) máy chủ từ chối trong gần một giờ. Hai thiết bị chung một mạng Wi-Fi có thể dùng chung giới hạn này. Nếu cần đo nhiều, hãy dùng máy chủ riêng. Cloudflare cũng có thể trả về HTTP 403 và đòi xác minh trình duyệt, khi đó app không đo được trên mạng đó. Hãy xem điều khoản của Cloudflare trước khi phát hành app rộng rãi.

Để chỉ đo Wi-Fi trên xe, chạy máy chủ riêng trên máy tính cắm dây trong cùng mạng, rồi nhập `http://<IP máy tính>:8080` vào app:

```
python3 tools/server.py 8080
```

## Build

Cần JDK 17 trở lên và Android SDK 35.

```
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :core:test             # kiểm thử phần đo và mã so sánh
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Phát hành

Tăng `versionCode` và `versionName` trong `app/build.gradle.kts`, commit, rồi đẩy tag trùng với `versionName`:

```
git tag v1.0 && git push origin v1.0
```

GitHub Actions sẽ chạy kiểm thử, build APK đã ký và đăng lên mục Releases. Quy trình cần hai secret trong repo:

- `RELEASE_KEYSTORE_BASE64`: file keystore (alias `release`) mã hóa base64
- `RELEASE_KEYSTORE_PASSWORD`: mật khẩu của keystore

Hãy sao lưu keystore. Nếu mất, bản mới không thể cài đè lên bản cũ.

## Khi xe chạy

AAOS che app khi xe di chuyển, và app sẽ dừng đo. App không khai báo `distractionOptimized`.

## Cấu trúc

- `core/`: phần đo và mã so sánh, Kotlin thuần, không phụ thuộc Android
- `app/`: giao diện Android
- `tools/server.py`: máy chủ đo riêng
