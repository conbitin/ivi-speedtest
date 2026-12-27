# IVI Speedtest

Đo tốc độ mạng trên màn hình xe (Android Automotive OS 11 trở lên) và trên smartphone (Android 8 trở lên) bằng cùng một app, cùng một cách đo, rồi so sánh hai kết quả.

## So sánh hai thiết bị

1. Mở **Máy chủ** trên cả hai thiết bị và chọn cùng một địa chỉ.
2. Đo trên từng thiết bị, lần lượt, không đo cùng lúc.
3. Nhập mã 16 ký tự của thiết bị này vào mục **So sánh** của thiết bị kia. Hai thiết bị không cần chung mạng hay tài khoản.

Nên bật **Đo 3 lần, lấy trung vị**, vì mạng dao động giữa các lần đo.

## Cách đo

| Chỉ số | M-Lab | Máy chủ riêng |
| --- | --- | --- |
| Tải xuống | 1 kết nối, 10 giây, bỏ 2 giây đầu | 6 kết nối, 10 giây, bỏ 2 giây đầu |
| Tải lên | Như trên, tính theo số byte máy chủ báo đã nhận | Như trên, tính theo số byte đã gửi |
| Ping, jitter | 10 ping WebSocket khi mạng rảnh | 20 yêu cầu HTTP trên kết nối đã mở |
| Ping khi tải | Độ trễ TCP do máy chủ đo | Ping HTTP trong lúc tải |

Ping là trung vị, jitter là trung bình chênh lệch giữa hai lần ping liền nhau. Vì hai cách đo khác nhau, chỉ so sánh các kết quả đo với cùng một loại máy chủ.

Ở 100 Mbps cho cả hai chiều, mỗi lần đo tốn khoảng 250 MB.

## Máy chủ

Mặc định là `mlab`: máy chủ gần nhất của [M-Lab](https://www.measurementlab.net/), đo bằng giao thức ndt7. Một số điều cần biết:

- M-Lab công khai kết quả và địa chỉ IP công cộng. App xin đồng ý trước lần đo đầu tiên. Xem [PRIVACY.md](PRIVACY.md).
- Mỗi thiết bị được đo tối đa 40 lần một ngày.
- Nếu dùng cho mục đích thương mại, hãy liên hệ M-Lab để đóng góp cho nền tảng. Xem [quy định sử dụng](https://www.measurementlab.net/aup/).
- Hai thiết bị có thể được đưa tới hai điểm đo khác nhau. Khi đó, nhập cùng một mã điểm đo trên cả hai máy, ví dụ `mlab:sin02`.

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
