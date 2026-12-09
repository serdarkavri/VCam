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

## Durum
- Aşama: Faz 0 bitti (v1.0.0, S25 Ultra'da açıldı). Bulgu: S25 Ultra'da Gece/HDR/Portre extension modları yok (sadece Foto/Video). Foto↔Video geçişinde rebind yüzünden vizör donup bulanıklaşıyor (bulanıklık upstream'in son-kare yer tutucusu); video modunda ayarlar hafif takılıyor. Faz 1: v1.1.0 Ultra HDR anahtarı eklendi (varsayılan kapalı, cihazda doğrulanmadı). Anahtar görünmezse Samsung HAL JPEG_R sunmuyor demek. Sonra: 1.3 doğrulama, 1.4 HDR gösterim, 0.6 rebind.
- Git: hata verirse `-c safe.directory=/storage/emulated/0/Download/Vcam` kullan.
