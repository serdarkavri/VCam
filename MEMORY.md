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
- Aşama: Faz 0.5 (ilk sürüm v1.0.0 yayını, bkz. `ROADMAP.md`). Kimlik, imza, CI hazır.
- Git: hata verirse `-c safe.directory=/storage/emulated/0/Download/Vcam` kullan.
