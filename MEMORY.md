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
- Aşama: Faz 1 bitti (v1.1.2, Ultra HDR kullanıcıda çalışıyor). Faz 2: v1.2.0 HDR video anahtarı eklendi (varsayılan kapalı, cihazda doğrulanmadı). Sıradaki: 2.3 doğrulama (platform muxer + HLG10 dosyası HDR olarak işaretleniyor mu), 2.4 oynatıcı HDR, 1.4 galeri HDR, 0.6 rebind. Not: kamera ayarları değişince startCamera ana thread'i bloke ediyor (Samsung HAL).
- Git: hata verirse `-c safe.directory=/storage/emulated/0/Download/Vcam` kullan.
