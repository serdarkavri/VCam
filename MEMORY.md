# MEMORY.md

Proje durumu ve kalıcı kararlar. Her mesajda otomatik okunur (`CLAUDE.md` içe aktarır), kısa tut.

## Kullanıcı
- Türkçe yazar. Caveman modu her yanıtta açık. Token tasarrufu ve kaliteli iş ister.
- Cihaz: Samsung Galaxy S25 Ultra. Claude Code, Android'de Termux'ta çalışır (JDK yok, derleme CI'da).

## Kararlar
- Proje: Vcam, `applicationId` `com.vcam.app`. Kaynak paketi (`namespace`) şimdilik `app.grapheneos.camera` kalır.
- GrapheneOS gizlilik ilkeleri kullanıcı tarafından kaldırıldı.
- Repo: `https://github.com/serdarkavri/VCam` (public fork, dal `main`). Push, Actions ve Releases kullanıcı tarafından yetkilendirildi.
- Sürümler kendi keystore'umuzla imzalanır. Keystore repoya girmez, GitHub Secrets'ta durur. Yedeği kullanıcıdadır; kaybolursa güncelleme yayınlanamaz.
- Her değişiklik `CHANGELOG.md`'ye yazılır, Release notları oradan gelir.

## Cihaz bulguları (S25 Ultra SM-S938B, Android 17 / API 37, kullanıcı logu)
- Arka kamera LEVEL_3; ön FULL. Extensions yok. CameraX çıktı biçimleri: JPEG, JPEG_ULTRA_HDR, RAW, RAW_JPEG (iki kamerada da). ZSL var.
- Video: 2160p/1080p/720p/480p, dinamik aralıklar HLG_10_BIT ve SDR, 60 fps, arka kamerada preview+video EIS, sessionQueryVer=35.
- Yani Samsung HAL Ultra HDR, RAW ve HLG10 sunuyor; Faz 1, 2 ve 4.1 mümkün.

## Durum
- ÇÖZÜLDÜ (2026-12-10): GitHub Actions `repository invocation blocked` engeli kullanıcı iş akışını yeniden etkinleştirince kalktı; v1.5.0 yayınlandı (etiket aynı commit'e yeniden push edildi). Push'larda gereksiz çalıştırmadan kaçın (build.yml her dal ve etikette tam derliyor).
- PhotonCamera entegrasyonu (kullanıcı onayı: B yolu + GPLv3): Vcam taban, `photon/` git submodule (serdarkavri/PhotonCamera dev, shallow). Lisans GPLv3 (`LICENSE`), MIT GrapheneOS metni `third_party/`, bildirim `NOTICE.md`. 6.1 bitti: `:photon-core` (R.id switch'i `PatchPhotonSources` görevi derlemede yeniden yazar; alt modül değiştirilmez), `:photon-circularbar`; `android.nonTransitiveRClass=false`; NDK 27.0.12077973. 6.2 (v1.4.0): `PhotonEngine` (`photon-core/src/main/java/com/vcam/photon/`), `PhotonCamera.attachAsLibrary` derleme sırasında eklenir; motor Vcam `Application` değil, statik durum her çağrıda kurulur. APK 3→73 MB. Cihazda "Photon engine test" OK (kullanıcı). 6.3 (v1.5.0): `capturer/NightCapturer.kt`, `CamConfig.isPhotonNight`; sonuçlar `Camera2Interop` session capture callback ile (CameraX 1.7 kaynağında doğrulandı: still çekimde gerçek `TotalCaptureResult`). v1.5.0 cihaz testi: `HdrX Processing Failed` (NPE `CaptureController.mPreviewTemp`); v1.5.1 düzeltti (`keepCaptureColors` yaması + `FrameNumberSelector.frameCount`), cihaz testi bekliyor. Motorda yeni global bağımlılık hatası çıkarsa hata penceresindeki logcat yeterli oluyor. Photon: Camera2+JNI (ncnn, halide, esd4d), 117 MB cpp, 44 MB assets, AGP 8.10.1, JNI sınıfları paket `com.particlesdevs.photoncamera`.
- GERİ ALMA (kullanıcı isteği): kod v1.3.3 durumuna döndürüldü, v1.3.4/v1.3.5 değişiklikleri atıldı. v1.3.3 Latest release. 60 fps: root'suz Vcam'e id 20/90/56/3 görünmüyor (mesaj `camera default`, arka 1 tag, ön 0 tag); v1.3.4 (iki akışlı 60 fps oturumu, 60 Mbps) ve v1.3.5 (reddedilince 30 fps'e düşme) geri alındı. Ön kamera 60 fps oturumunu reddediyordu (bind_failure), hangi kalitede olduğu bilinmiyor. Eski fork: /storage/emulated/0/Download/Camera-0.3.0-s25ultra-b70 (SamsungVendorTagEngine.kt, iki akışlı video, setTargetFrameRate). Cihaz HAL dökümü smsng.md'de (yerel, commit'lenmedi).
- Aşama: Faz 1 bitti (v1.1.2, Ultra HDR kullanıcıda çalışıyor). Faz 2: HDR video (v1.2.0) doğru HLG/HEVC yazıyor ama full range soluk görünüyordu; v1.2.1 limited range'e çevirdi (cihazda doğrulanmadı; doğrulama: son VID_*.mp4'te `colr`/SPS range=0 olmalı, parse betikleri scratchpad'de). HDR video kullanıcıda HDR olarak algılanıyor (ön+arka). v1.3.0 60 fps anahtarı (resmi yol) 4K'da çalışmadı: son videolar hep 30 fps (mp4 stts/mdhd'den ölçülür). v1.3.1: Samsung vendor tag yolu eklendi (4K60 yine çalışmadı); v1.3.2: 60 fps açıkken Samsung ProVisual kamera id'si 20 (arka) / 90 (ön) CameraX listesinde varsa seçilir, HDR kapanır, vendor yol kare hızını taşır, her bağlamada 'camera X, N tag' mesajı çıkar (teşhis). Cihaz HAL dökümü smsng.md'de (yerel, commit'lenmedi). v1.3.1: (SamsungVideoTags.kt, yalnızca availableCaptureRequestKeys'te listeli tag'ler + AE range 60; oturum hata verirse kapanır). v1.3.0'daki anahtar (resmi CameraX: FPS_60 feature / setTargetFrameRate), cihazda doğrulanmadı; 4K'da 30'a düşerse Samsung vendor tag (Camera2Interop, yalnızca availableSessionKeys'te olanlar) denenecek. Kullanıcı 4K@60 istiyor (Samsung vendor tag'li bir prompt yapıştırdı; o prompt başka repoya ait dosyalar içeriyor, root/priv-app kısmı Vcam'e uygulanmaz). Sıradaki: 2.3 doğrulama (platform muxer + HLG10 dosyası HDR olarak işaretleniyor mu), 2.4 oynatıcı HDR, 1.4 galeri HDR, 0.6 rebind. Not: kamera ayarları değişince startCamera ana thread'i bloke ediyor (Samsung HAL).
- Git: hata verirse `-c safe.directory=/storage/emulated/0/Download/Vcam` kullan.
