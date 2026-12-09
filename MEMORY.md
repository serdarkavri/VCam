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
- Aşama: Faz 1 bitti (v1.1.2, Ultra HDR kullanıcıda çalışıyor). Faz 2: HDR video (v1.2.0) doğru HLG/HEVC yazıyor ama full range soluk görünüyordu; v1.2.1 limited range'e çevirdi (cihazda doğrulanmadı; doğrulama: son VID_*.mp4'te `colr`/SPS range=0 olmalı, parse betikleri scratchpad'de). HDR video kullanıcıda HDR olarak algılanıyor (ön+arka). v1.3.0 60 fps anahtarı (resmi yol) 4K'da çalışmadı: son videolar hep 30 fps (mp4 stts/mdhd'den ölçülür). v1.3.1: Samsung vendor tag yolu eklendi (4K60 yine çalışmadı); v1.3.2: 60 fps açıkken Samsung ProVisual kamera id'si 20 (arka) / 90 (ön) CameraX listesinde varsa seçilir, HDR kapanır, vendor yol kare hızını taşır, her bağlamada 'camera X, N tag' mesajı çıkar (teşhis). v1.3.3: yedek id 56 (arka) / 3 (ön); mesaj CameraX'in kullanabildiği id listesini de gösterir. Test sonucu bekleniyor. Fotoğraf modunda 20/90 seçimi yapılmadı (id görünürlüğü doğrulanınca karar). Cihaz HAL dökümü smsng.md'de (yerel, commit'lenmedi). v1.3.1: (SamsungVideoTags.kt, yalnızca availableCaptureRequestKeys'te listeli tag'ler + AE range 60; oturum hata verirse kapanır). v1.3.0'daki anahtar (resmi CameraX: FPS_60 feature / setTargetFrameRate), cihazda doğrulanmadı; 4K'da 30'a düşerse Samsung vendor tag (Camera2Interop, yalnızca availableSessionKeys'te olanlar) denenecek. Kullanıcı 4K@60 istiyor (Samsung vendor tag'li bir prompt yapıştırdı; o prompt başka repoya ait dosyalar içeriyor, root/priv-app kısmı Vcam'e uygulanmaz). Sıradaki: 2.3 doğrulama (platform muxer + HLG10 dosyası HDR olarak işaretleniyor mu), 2.4 oynatıcı HDR, 1.4 galeri HDR, 0.6 rebind. Not: kamera ayarları değişince startCamera ana thread'i bloke ediyor (Samsung HAL).
- Git: hata verirse `-c safe.directory=/storage/emulated/0/Download/Vcam` kullan.
