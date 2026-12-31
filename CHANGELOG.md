# Changelog

Vcam is a fork of GrapheneOS Camera (upstream version 95). Newest entry on top.

## v1.36.11

Rust RAW render motoru v0.6.2: `v1.36.10` S25 Ultra ayna selfiede (`183210`, kıyas Viewfinder `183240`) görülen soluk/düşük kontrastlı görünüm (`Y=222` gri beyaz tavanı, `-24..-34` orta ton/cilt kararması ve `-%20` doygunluk kaybı) giderildi. Koyu örme kumaştaki NPU karo artefaktının `v1.36.10`'da temizlendiği cihaz fotoğrafında (`183210`) doğrulandı; yeni ton ve doygunluk değişiklikleri S25 Ultra cihaz doğrulaması bekliyor.

- **Çift parlak alan sıkıştırması kaldırıldı (`vcam-render/rust/src/viewfinder.rs`, `lib.rs`):** `y_target` parlak kırılma noktası `0.70 → 0.85`, kırpılmış vizör hedefi `lg_clip` `0.775 → 0.88`, `vf_tone_grid` güvenlik omzu `0.74/1.28 → 0.88/1.30` düzeyine çekildi; pozitif keskinleştirme üst sınırı `0.90..0.97` yapıldı. Parlak duvarlar `222` gri tavanı yerine `241+` temiz beyaza ulaşırken kırpılmış gökyüzünde 16-bit bulut dokusu korunur.
- **Siyah giyside orta ton kararması giderildi (`build_spatial_tone_grid`, `fit_viewfinder`, `lib.rs`):** `lg_mean` hesabına orta ton ağırlığı (`0.15 + 0.85 * smoothstep(0.004, 0.035, y_raw)`) eklenerek siyah kazak/mont alanlarının ortalama kazancı aşağı çekmesi önlendi; parlak gökyüzü korumasında (`delta < 0 && y_raw > 0.45`) sönümleme `0.96` ile gökyüzünü patlatmadan tutar; `blend` eğrisi `0.60..0.75` korelasyonda tam eşleşmeye ulaşır. Yedek hatta `p70_cap` devredeyken `white` referansı orantılı ölçeklenir.
- **Nötr koruyan vizör doygunluk eşlemesi (`fit_sat_scale`, `suppress_shadow_color_casts_srgb`):** Paralaks korumalı `3×3` matris sınırı (`MAX_MATRIX_CHANGE = 0.08`) korunurken kalan doygunluk farkı sRGB kroma uzayında (`cr >= 0.08, cv >= 0.11`, krem duvarlar hariç) doğrudan ölçülüp nötr beyaz/grilere dokunmadan `sat_scale` (`0.90..1.38`, raporda `sat=`) olarak uygulanır. `vf_guided` modunda `shadow_chroma` yalnız dip siyah gürültü tabanına (`max_s < 0.14`, sRGB `< 36`) indirildi; koyu sıcak cilt ve kırmızı kumaş gölgeleri canlılığını korur.

## v1.36.10

Rust RAW render motoru v0.6.1, `:npu-denoise` ve `NightCapturer` kararlılık güncellemesi: `v1.36.9` S25 Ultra testlerinde (`190153`, `084438`, `084506`, `084517`) görülen koyu örme kumaşta sarı/mavi NPU karo artefaktları, deklanşör sonrası 2,2 sn gecikme/yeniden pozlama kayması, 3B paralaks kaynaklı camgöbeği beyaz kayması, sütlü sisli vizör tabanı / düzleşmiş güneş-gölge ayrımı ve koyu gölgede mavi/macenta ton sapmaları giderildi. S25 Ultra cihaz doğrulaması bekliyor.

- **NPU koyu kumaş karo koruması (`NpuDenoiser.java`):** `nafnet_sidd_width32_fp16.tflite` (QNN HTP FP16) çıktısındaki `NaN`/`Inf` ve `[0,1]` dışı değerler temizlenir; `32×32` alt bloklarda (bilineer `8×8` harita) sarı/mavi DC renk kayması düşülür ve koyu yüksek enerjili/sapmalı bloklarda (`inY < 0.16 && (mad > 0.055 || maxDc > 0.015)`) güç yumuşakça kısılır. Luma ve kroma değişimi parlaklık orantılı sınırlandı (`maxLuma = min(MAX_LUMA_DELTA, 0.16*sy + 0.004)`, `maxChroma = min(0.028, 0.18*sy + 0.004)`).
- **Düşük gecikmeli burst ve vizör pozlama kilidi (`NightCapturer.kt`):** `rustRender` açıkken (`vcamPlus` kapalı olsa bile) `lowLatency` etkinleşir; ~1,2 sn CameraX bırakma beklemesi kalkar ve vizörün parlak pencere korumalı `previewExposure` değeri korunarak yeniden pozlama kayması (`084506` → `084517`) engellenir. `expectedWaitMs` süresi `shot.lowLatency` ile `QUICK_CAMERA_SWAP_MS` kullanır.
- **Paralaks korumalı renk matrisi ve yumuşak geçiş (`vcam-render/rust/src/viewfinder.rs`):** `collect_pairs` standartlaştırılmış log-parlaklık paralaks kontrolü (`dz > 0.70` ret, `(dz / 0.35)^2` ağırlık) ekler; yakın pencere direğinin mavi gökyüzüyle eşleşip nötr beyaz kamyonu camgöbeğine çekmesi önlenir. `MOST_SHIFT = 5`, `LEAST_FINE_CORR = 0.64`, `SYMMETRY_FINE_CORR = 0.68`, `NEUTRAL_SPREAD = 0.09`, `RIDGE = 0.10`, `MOST_LOG_GAIN = 0.46`, `MAX_MATRIX_CHANGE = 0.08`; korelasyon `0.62..0.80` aralığında `blend` çarpanı matrisi birim matrise, ton ızgarasını `lg_mean` ortalamasına yumuşakça söndürür.
- **Sütlü sis tabanı, makro kontrast ve gölge renk temizliği (`viewfinder.rs`, `lib.rs`):** `build_spatial_tone_grid` 2. yüzdelik `vf_pedestal` sis tabanını çıkarır, `3×3` yerel yapısal uyum (`d_struct`) ve 8 geçişli RAW kenar kilitli bilateral düzeltme uygular, makro HDR farklarını `0.74` oranında (`-1.10..+1.22`) dengeler ve `gain_at` yerel detayını `0.18` (`-0.24..+0.24`) seviyesine çıkarır. `vf_tone_grid` ve yedek hat ortak `suppress_shadow_color_casts_srgb` ve `calm_magenta_fringe_srgb` yardımcılarını kullanır; koyu pantolon mavi kayması ve köşe LSC macenta cilt saçağı sıcak ciltlere (`G >= B`) dokunmadan temizlenir.

## v1.36.9

Rust RAW render motoru v0.6.0: `v1.36.8` S25 Ultra testlerinde (`170044`, `170100`, `170234`) görülen patlamış beyaz gökyüzü, ezilmiş gölgeli bahçe ve siyah montlu selfiede aşırı pozlanan/kırmızı kırpılan yüz hataları, kör global yüzdelik yerine **16-bit vizör kılavuzlu uzamsal HDR ton + doğrusal renk mimarisi** ile giderildi. S25 Ultra cihaz doğrulaması bekliyor.

- **Vizör kılavuzlu 16-bit uzamsal HDR ve doğrusal 3×3 renk (`vcam-render/rust/src/viewfinder.rs`, `PhotonEngine.java`, `RustRenderer.java`, `jni.cpp`):** Deklanşör anındaki canlı vizör karesi (uzun kenarı en çok 256 px, siyah kenarlıklar kırpılmış) doğrudan Rust 16-bit doğrusal RAW aşamasına aktarılır. `24`/`64` hücrelik 8 yönlü hizalama (kimlik ölçek/kayma öncelikli, simetri tie-breaker'lı), sağlam doğrusal beyaz dengesi + `3×3` renk matrisi (`MAX_MATRIX_CHANGE = 0.18`), hareketli dal/nesne ayıklamalı `64×48` RAW kenar kilitli joint-bilateral kazanç haritası ve `3×3` rasyonel bilateral piksel büyütme uygulanır. Vizör tonu aktifken `natural_tone_srgb`, `skin_harmony_srgb` ve `SAT_BOOST` atlanır; rapor EXIF `ViewfinderColour=` alanına yazılır.
- **Kırpılmış vizör gökyüzünde 16-bit bulut kurtarma:** Vizörün `255` doyduğu parlak hücrelerde piksel başına düz eşleme yerine ortak sıkıştırma kazancı (`0.775 / raw_clip_peak`) kullanılır; 16-bit RAW bulut dokusu ve gradyanı korunur.
- **Sahte `255` gökyüzü patlaması kaldırıldı (`sensor_clip_t`):** `v0.5.1`'deki `raw_max > 0.82` eşiği kırpılmamış bulut/duvarları omuz eğrisinden sonra zorla `255` yapıyordu. Tek kanal Bayer kırpılma rekonstrüksiyonu (`raw > 0.82`) korunurken son beyazlama eşiği gerçek fiziksel sensör doygunluğuna (`raw_max > 0.94 && wb_min > 0.94`) çekildi.
- **Night modu ve eşleşmesiz yedek hat (`LocalToneMap`, `p70_cap`):** `Night` modunda (`match_tone = false`) yalnızca vizör beyaz dengesi/renk matrisi uygulanıp parlaklık açma yedek hatta bırakılır. Yedek hatta `s50 < 0.35` siyah giysi durumunda `p70_cap` aşırı pozlamayı sınırlar; `3×3` kenar korumalı `LocalToneMap` yüksek dinamik aralıklı gölgeleri `+1.45x` ek kazançla açarken parlak gökyüzünü `0.14` oranında geri çeker. Keskinleştirme geçişinde `max > 0.92` baskın kanal kırpılma koruması eklendi.

## v1.36.8

Rust RAW render motoru v0.5.1: `v1.36.7` cihaz testlerinde (kıyas: stok/Camera `133804`) görülen kırmızı kararma/beneklenme, neon pembe patlamış alanlar, beyaz tavanın pembeleşmesi ve ters ışık mor cilt tonu giderildi. S25 Ultra cihaz doğrulaması bekliyor.

- **Kırmızı renk çökmesi ve beneklenme (`render_fp16_bayer`):** v0.5.0'daki doğrusal gamut eğrisinin (`y_raw / (y_raw - min_raw)`) kırmızı kanalı `y_raw <= 1e-5` sınırında kesintili çökertmesi kaldırıldı. Gölge mor/mavi bastırma ve `shadow_chroma` artık `y` parlaklığı yerine `max(R, G, B)` değerine bakıyor; koyu/parlak doygun kırmızı (yangın tüpü vb.) kararmadan canlı kalıyor.
- **Yeşil kanal erken kırpılması (`raw_g > 0.80`):** Gün ışığı beyaz dengesinde yeşil kanal kırmızı ve maviden ~1 stop önce doyup pembe/macenta kenar oluşturuyordu. Kırpılan Bayer kanalları matris öncesi beyaz dengeli uzayda diğer iki kanaldan yeniden kuruluyor; kanal bazlı `lsc_r/g/b` ve `sensor_clip_t` ile pembe saçaklanma yerine temiz beyaz üretiliyor.
- **Beyaz tavan koruması (`ViewfinderColour`, `PhotonEngine.java`):** `apply()` parlak nötrleri (`inMin 0.78..0.97`) birim matrise söndürerek `(255,255,255)` beyazının pembe `(255,249,255)` kalmasını önler ve taşan kanalları parlaklığa doğru yuvarlar. Rust yolunda `maxMatrixChange = 0.16` sınırı eklendi.
- **Ters ışık soğuk cilt (`skin_harmony_srgb`):** Alt ton sınırı `-28° → -52°` (doygunluk sınırı korumalı) genişletildi; mavi gökyüzü altında moraran yüzler sıcaklığa çekiliyor.

## v1.36.7

Rust RAW render motoru v0.5.0: beyaz noktası çökmesi, sütlü siyah/mavi gölge kayması, pembe/macenta cilt ve kırmızı kanal kırpılması, turuncu yelekte negatif kanal kesilmesi ve yüksek dinamik aralıklı yerel ton eksikliği giderildi. S25 Ultra cihaz doğrulaması bekliyor.

- **Beyaz noktası & kırpılmış pencere (`estimate_white`, `highlight_shoulder`, `sensor_clip_t`):** `MAX_GAIN = 2.15`, `TARGET_LIN = 0.25`, `HIGHLIGHT_TARGET = 0.98`; örnekleme merkez %85 alanına alındı (`MAX_WHITE = 1.65`, `KNEE = 0.62`). Düşük pozlanmış beyaz duvarlar `white_boost` (`1.0–1.75x`) ile gri yerine temiz beyaza taşınır. Sensörde fiziksel olarak doymuş pencere/güneş pikselleri (`raw_max > 0.94`, `raw_min`) omuz eğrisinden sonra beyaza çekilir.
- **Siyah noktası & gölge renk baskılama (`srgb_eotf`, `flare`):** Uyarlamalı parlama/sis tabanı kesintisi (`lin005 * 0.74`, en çok `0.024`) `LocalToneMap` öncesinde uygulanır; kontrast kontrolü `lin94_post - lin005 > 0.10` olduğu için koyu alanın yarısından fazlası siyah olan sahnelerde de çalışır. Gölgede mor (`R > G && B > G`) yanında soğuk mavi kumaş kayması (`B > G`, mutlak kroma `chroma_s` korumalı) bastırılır.
- **Ton, cilt ve gamut koruması (`apply_tone_luma_preserving`, `skin_harmony_srgb`):** Gerçek %75 parlaklık korumalı ton eğrisi (`mids = 0.18`, `s = 0.22`) ve tepe kanal yumuşak sıkıştırması uygulandı. `ProPhoto -> sRGB` sonrası negatif kanallara yumuşak gamut sıkıştırma eklendi. Cilt uyumu pembe/macenta tonları sıcak şeftaliye çeker ve kızarıklığı `-8%..-22%` yumuşatır; `SAT_BOOST = 1.06` parlak/dip koruma kapılıdır.
- **Yerel ton eşleme (`LocalToneMap`):** Ters ışık ve sert güneş sahneleri için 2 geçişli kenar korumalı bilateral ızgara eklendi; gölgedeki yüzler hare oluşturmadan aydınlatılır.
- **Renk eşleme (`NightCapturer.kt`, `PhotonEngine.java`):** `rustRender` yolunda `SamsungColour.begin` ve `ViewfinderColour.match` etkinleştirildi (`VcamPlus` kapalı olsa bile).

## v1.36.6

Rust RAW render motoru v0.4.0: soluk, gri örtülü görünüm giderildi; ışık ve renkler stok kameraya yaklaştırıldı (kıyas: 244901 / stok 244900).

- **Beyaz noktası (`estimate_white`, `highlight_shoulder`):** Eski omuz eğrisi beyaza hiç ulaşmıyordu, beyaz duvar ve kapı gri kalıyordu. Eğri artık sahnenin en parlak seviyesinde (99,5. yüzdelik) tam beyaza varır.
- **Pozlama:** Hedef orta ton `0.145 → 0.29`, en yüksek kazanç `1.55x → 1.9x`, 94. yüzdelik parlaklık sınırı `0.78 → 1.0`. Parlak sahnelerde sınır kazancı tutmaya devam eder.
- **Ton ve renk:** Üst orta tonlara (cilt, duvar) ışık, S-eğrisi `0.12 → 0.20`, `SAT_BOOST 1.09 → 1.15`.
- Sensör patlaması beyaz kurtarma eşiği kazançtan bağımsız ölçülür; artan pozlama patlamamış renkleri soldurmaz.

## v1.36.5

Rust RAW render motoru v0.3.9: karanlık köşelerdeki parlaklık kumlanması azaltıldı.

- **Gölgeye özel parlaklık gürültü filtresi (`denoise_shadow_luma`):** Lens gölgeleme çarpanı karanlık köşelerde gürültüyü de yükseltiyordu; v0.3.8 yalnız renk gürültüsünü temizliyordu. Koyu alanlarda (`luma < 0.24`) 5×5 (adım-2) kenar korumalı ortalama uygulanır, daha parlak alanlar değişmez.
- **Yerel gürültü ölçümü (`ShadowNoise`):** Filtre gücü 32 px bloklarla ölçülür: köşede güçlü, temiz gölgede zayıf. Gölgesi temiz fotoğrafta hiç çalışmaz.
- Filtrelenen gölgede keskinleştirme aynı oranda kısılır.

## v1.36.4

NPU Denoiser detay koruma güncellemesi: bulanıklaştırma ve çamurlaşma giderildi.

- **Dengeli güç & karo bazlı uyarlama (`NpuDenoiser.java`):** Maksimum güç `0.85 → 0.52`, taban `0.35 → 0.22` ve temiz karo atlama eşiği `0.7 → 0.95` yapıldı; her karo kendi gürültü seviyesine göre güç alır.
- **Kenar/detay korumalı parlaklık sınırı (`MAX_LUMA_DELTA = 0.035`):** NAFNet'in renk gürültüsü temizliği tam korunurken parlaklık (luma) değişimi sınırlandırıldı; yazı, logo, saç ve gözenek dokusu artık bulanıklaşmaz.

## v1.36.3

Rust RAW render motoru v0.3.8: karanlık köşelerdeki morarma (magenta cast) ve düşük ışık renk gürültüsü giderildi.

- **Karanlık köşe morluk baskılama (`y_srgb < 0.22`):** Sensör karanlık akımı ve lens gölgeleme çarpanının gölgelerde oluşturduğu mor/macenta taşması (`R > G && B > G`) nötrlenerek gerçek siyaha çekildi (cilt tonu ve parlak mor alanlar etkilenmez).
- **Derin gölge doygunluk sınırı & geniş chroma yumuşatma:** `y < 0.14` altında chroma yumuşakça dengelendi ve gölge chroma filtresi 5×5 (adım-2) alana genişletildi.

## v1.36.2

En iyi fotoğraf çekimi için varsayılan motor ayarları güncellendi (`CamConfig.kt`).

- **Varsayılan aktif motorlar:** `PHOTON_ENGINE = true`, `RUST_RENDER = true`, `NPU_DENOISE = true` ve `PHOTOFOTO_HDR = true` (Enhanced dynamic range) temiz kurulumlarda ve sıfırlamalarda varsayılan olarak açık gelir.

## v1.36.1

Rust RAW render motoru v0.3.7: koyu gölgelerdeki renk beneklenmesi (chroma noise) temizlendi.

- **Gölge chroma yumuşatma (`c < 0.22`):** Sadece koyu gölgelerde çalışan 3×3 chroma filtresi eklendi; parlaklık (luma) ve doku/kenar keskinliği korunurken karanlık bölgelerdeki kırmızı/yeşil/mor renk benekleri temizlenir.
- **Gölge doygunluk koruması:** `SAT_BOOST` en koyu alanlarda (`y_srgb < 0.05..0.22`) kademeli olarak 1.0'a indirilerek sensör gürültüsünün abartılması önlendi.

## v1.36.0

"Liquid Glass" ek ayarı (ROADMAP 15.7): More settings > General. Varsayılan kapalı, Android 13 ve üstünde görünür. Cihaz testi bekliyor.

- **Cam yüzeyler:** sol üst ok düğmesi, kamera çevirme düğmesi ve hızlı ayar kutusu. Cam, arkasındaki canlı vizörü kenarlarda büker ve renkleri hafifçe ayırır, ortada bulanıklaştırır. Kenarda ışık çizgisi var, basınca parlar (`ui/ViewfinderGlass.kt`).
- **Nasıl:** vizör ayrı bir yüzeyde çizildiği için saniyede en çok 30 kez 1/6 boyutta kopyalanır (video kaydında 10 kez), AGSL gölgelendirici bu kopyayı kırar. Uygulama arka plandayken ya da cam görünmüyorken kopya alınmaz.
- **Okunabilirlik:** kutu camı koyu tonlu, satırları daha koyu.
- **Düzeltme (ayar kutusu):** telefon yan tutulunca kutu ekrana sığmıyor, başlık ve üç nokta dışarıda kalıyordu. "16:9" yazısı iki satıra bölünüyordu. Kutu kapalıyken görüntü oranı değişirse bir sonraki açılışta 96 piksel aşağıda duruyordu.

## v1.35.0

Material 3 Expressive arayüz, adım 3 ve 4 (ROADMAP 15.3, 15.4): sol üstten açılan ayar kutusu ve ayarlar sayfası baştan tasarlandı. Cihazda görsel doğrulama bekliyor.

- **Ayar kutusu:** opak yüzey, 28dp köşe, üstte "Photo settings" / "Video settings" başlığı. "More settings" artık kutunun sağ üstündeki üç nokta düğmesi. Beş düğme (konum, oran, fener, flaş, ızgara) 56dp yuvarlak kare, açıkken vurgu renginde daireye dönüşüyor ve altında adı yazıyor.
- **Satırlar:** kutu ve sayfa aynı parçalı listeyi kullanıyor (`ui/SettingsGroup.kt`, Material `ListItemLayout`). Gizli satırlar sayılmaz, dış köşeler hep görünen ilk ve son satırda. Anahtarlar tam boy, içinde onay ya da çarpı simgesi. Açılır listeler tonal hap.
- **Ayarlar sayfası:** kaydırınca küçülen orta boy başlık, bölüm başına gruplu satırlar, kısa kalite alanı, depolama satırında sıfırlama düğmesi. Test düğmeleri "Diagnostics" bölümünde.
- **Animasyon:** kutu sol üstteki ok düğmesinden büyüyerek açılıyor, oraya küçülerek kapanıyor.
- **Düzeltme:** "Self illumination" kapatılınca mod şeridi eski renklere dönüyordu, artık temadaki renklerine dönüyor.
- Ayar adları cümle yazımına geçti. Kullanılmayan 12 çizim ve eski ölçüler silindi.

## v1.34.1

- **Düzeltme:** v1.34.0'da mod geçişi donuyordu (Viewfinder ve PhotoFoto'ya geçince bulanık kare vizörde kalıyor, kamera eski modda çalışıyordu). Seçili sekmenin kalın yazısı sekmeyi 1 piksel genişletiyor, `BottomTabLayout` şeridi yeniden yerleştirirken bekleyen mod geçişini iptal ediyordu. Seçili ve seçili olmayan sekme artık aynı yazı stilini kullanıyor.

## v1.34.0

Material 3 Expressive arayüz, adım 1 ve 2 (ROADMAP Faz 15): tema temeli ve vizör. Pixel Kamera 10.1 arayüzü baz alındı (`docs/m3e.md`). Cihazda görsel doğrulama bekliyor.

- **Tema:** `Theme.Camera` → `Theme.Material3Expressive.Dark.NoActionBar`, `Theme.App` → `Theme.Material3Expressive.DayNight.NoActionBar`, `Theme.Viewer` → `Theme.Material3Expressive.DayNight`, ayar penceresi → `ThemeOverlay.Material3Expressive.MaterialAlertDialog.Centered` (Material 1.14.0). Dinamik renk Expressive örtüsüyle `App`'teki mevcut çağrıdan gelir. Yeni jeton dosyası `values/styles_m3e.xml`.
- **Deklanşör:** düz beyaz daire + yarı saydam halka (basınca küçülür, vurgu rengi alır). Video modunda 60dp kırmızı disk, kayıtta yuvarlatılmış durdurma karesine döner (köşe 30dp → 14dp, `VideoCapturer`).
- **Yan düğmeler:** kamera çevirme ve galeri düğmeleri tonal yuvarlak kare, galeri küçük resmi yuvarlak kare (`ShapeAppearance.Vcam.Square`). Yeni fotoğraf "fotomaton" animasyonuyla yuvanın üstünden düşer; sistem animasyonları kapalıysa hareket yok.
- **Mod şeridi:** cümle yazımı (Camera, Video, Night, PhotoFoto, Viewfinder...), seçili mod vurgulu etiket ve ikincil konteyner hapı, şerit 36dp.
- **Üst ok düğmesi** surface-container hapı, **kayıt süresi** koyu hap + kırmızı nokta, **yükleme göstergesi** `LoadingIndicator` (`previewLoader` artık `View`), yakınlaştırma çubuğu tutamağı ve odak halkası (2dp).
- **Araç:** `tools/resvalidate` (aapt2 ile uygulama ve bağımlılık kaynaklarını yerelde doğrular, Kotlin'e bakmaz), `docs/m3e.md`.
- Kaldırıldı: `circle`, `option_circle`, `white_option_circle` çizimleri (yerine `side_button_fill`, `side_button_ring`).

## v1.33.10

Rust RAW render motoru v0.3.6: sert ışıkta parlaklık patlaması önleme ve gölge kıvrım detayı iyileştirmesi.

- **94. yüzdelik parlaklık koruması (`estimate_exposure_gain`):** Koyu iç mekân + parlak pencere/güneşli cilt sahnelerinde gain tavanı 94. yüzdeliğe göre sınırlandırıldı (`hl_cap`); güneş vuran yanak, kulak ve beyaz kart artık kolayca patlamaz.
- **Yumuşak highlight omuzu (`highlight_shoulder`):** Eşik lineer `0.62 → 0.46` seviyesine çekilerek parlak cilt tonlarında daha pürüzsüz geçiş sağlandı.
- **Gölge kıvrım detayı:** `BLACK_TRIM` `0.0025 → 0.0015`, S-curve `0.14 → 0.12` ve gölge açma `0.06 → 0.07` yapılarak siyah boyunluk/kumaş katlarındaki ezilme azaltıldı.

## v1.33.9

Rust RAW render motoru v0.3.5: gökyüzü ve yaprak kenarlarındaki beyaz/mavi hale (halo) hatası düzeltildi.

- **Gerçek sensör doygunluğu eşiği:** Parlaklık düzeltme eşiği `lin_luma > 0.85` / `wb_min > 0.55` yerine `lin_luma > 1.35` / `wb_min > 0.88 && wb_max > 1.05` olarak yükseltildi ve hedef beyaz `lin_luma` ile sınırlandı; mavi gökyüzü artık beyaza patlayıp yaprak etrafında hale oluşturmaz.
- **Cilt tonu sıcaklığı (`skin_harmony_srgb`):** Soğuk havadaki pembeleşmeye karşı `+2.5° → +3.2°` sıcak dengeleme.

## v1.33.8

Rust RAW render motoru v0.3.4: Viewfinder tarzı canlı, soluk olmayan sıcak renk ve cilt tonu.

- **Renk canlılığı (`SAT_BOOST`):** `1.03 → 1.09` ile solukluk giderildi (nötr griler bozulmadan).
- **Cilt sıcaklığı (`skin_harmony_srgb`):** `+2.5°` sıcak şeftali-altın kayması ve `+8%` sağlıklı cilt doygunluğu (turuncu yeleğe dokunmadan).
- **Ton eğrisi karışımı (`apply_tone_luma_preserving`):** `%20 luma / %80 kanal` ile daha dolgun orta ton renk yoğunluğu ve derin siyahlar.

## v1.33.7

Rust RAW render motoru v0.3.3: derin siyah/kontrastı koruyarak canlı ve doğal yüz tonlarını (`243814` / `243727` tarzı) geri getirir.

- **Canlı cilt doygunluğu (`skin_harmony_srgb`):** Cilt bandındaki `-10%` doygunluk kısma kaldırıldı (`sat` aynen korunur), ton kaydırması `+5.5° → +1.5°` ile çok hafif tutuldu.
- **Kontrast karışımı (`apply_tone_luma_preserving`):** `%75/%25` yerine `%40 luma / %60 kanal` karışımı ile derin siyahlar ve net kontrast korunurken yüzün canlı, sıcak tonu geri geldi.

## v1.33.6

Rust RAW render motoru v0.3.2 (doğal sıcak cilt tonu uyumu) ve Rust modunda gereksiz VcamPlus LUT atlama.

- **Parlaklık korumalı kontrast (`apply_tone_luma_preserving`):** S-eğrisi artık %75 parlaklık (luma) koruyarak uygulanır; derin siyah ve 3D kontrast korunurken ciltte pembe-kırmızı doygunluk artışı önlenir.
- **Doğal cilt tonu uyumu (`skin_harmony_srgb`):** Yalnız orta doygunluktaki pembe-kırmızı cilt bandında (`sat 0.07–0.58`, `hue -22°..+24°`) tonu hafifçe sıcak şeftaliye (`+5.5°`) kaydırıp burun/yanak kızarıklığını (`-10%`) yumuşatır; yüksek doygunluklu turuncu yeleğe ve nötr duvarlara dokunmaz.
- **Hız iyileştirmesi (`PhotonEngine.process`):** `Rust RAW render` açıkken kullanılmayan `VcamPlus.faceLift` piksel taraması ve 33³ PNG LUT disk yazımı atlanır.

## v1.33.5

NPU Denoiser (`:npu-denoise`) kararlılık, döşeme birleşim izi ve bellek düzeltmeleri.

- **4 kenarlı smoothstep döşeme harmanlama (`NpuDenoiser.run`):** Gürültülü bir döşemenin sağındaki veya altındaki temiz döşeme atlandığında oluşan sert 1 px kare birleşim izi giderildi; ayrıca tüm döşemeler temizse 48 MB kopya bellek hiç ayrılmıyor.
- **Geçici hata sonrası otomatik toparlanma:** QNN/NPU geçici hata verdiğinde motor kalıcı olarak kilitlenmek yerine 10 saniye bekleme sonrası yeniden başlatılabiliyor.
- **Gereksiz JPEG açmayı engelleme (`NpuJpeg.denoise`):** Backend `NPU` değilse 12 MP JPEG açma ve ~96 MB bellek ayırma atlanıyor; olası çalışma zamanı hataları fotoğrafı kaybetmeden orijinal JPEG'e düşüyor.

## v1.33.4

Rust RAW render motoru v0.3.1: daha tok siyahlar ve net kontrast ince ayarı.

- **Siyah noktası ve kontrast:** Doğrusal uzayda hafif siyah noktası temizliği (`0.0025`), gölge sisini azaltan daha dengeli orta-gölge kaldırma (`0.14 → 0.06`) ve daha belirgin filmic S-eğrisi (`0.08 → 0.14`).

## v1.33.3

Rust RAW render motoru v0.3.0: yönlü (Hamilton-Adams) demosaic, ters ışık yüz/gölge dengesi ve gölge gürültüsü koruması.

- **2 geçişli yönlü demosaic (Hamilton-Adams):** Yeşil kanalı yatay/dikey kenar gradyanına göre, R/B kanallarını renk farkı (`R-G`, `B-G`) üzerinden enterpole eder; tel örgü, ince dallar ve saç tellerinde renk saçaklanmasını azaltır.
- **Ters ışık dengesi & siyah korumalı nefes eğrisi:** Pozlama ölçümü 38. ve 55. yüzdeliği harmanlar (`1.0x–1.55x`); sıfır siyahı bozmadan koyu-orta tonlara hafif nefes payı vererek gökyüzü önündeki yüzleri ve koyu ağaç yapraklarını okunur kılar.
- **Gölgede azaltılmış keskinleştirme:** Koyu gölgelerde (`luma < 0.25`) keskinleştirme gücü %35'e iner; orta ve parlak tonlar tam netlikte kalır.

## v1.33.2

Rust RAW render motoru v0.2.1: derin turuncu/cilt renk koruması ve güneş kırpılma (magenta) düzeltmesi.

- **Tepe kanal renk korumalı omuz (`max(R,G,B) > 0.62`):** Kırmızı gibi doygun kanalların `1.0`'da kesilip sararmasını önler; reflektör yelek ve cilt tonları v0.1.0'daki zenginliğinde kalır.
- **Daha muhafazakâr pozlama kazancı (`1.0x–1.45x`):** Güneşli/parlak sahnelerde aşırı açılmayı engeller.
- **Kırpılmış parlak alan beyaz kurtarma:** Doğrudan güneş gibi sensör doygunluğuna ulaşan bölgelerde yeşil/kırmızı kanalları yumuşakça nötr beyaza çekerek pembe/magenta lekeyi ortadan kaldırır.

## v1.33.1

Rust RAW render motoru v0.2.0: vizör (`243682`) parlaklığı, derin siyahlar ve mikro doku kalibrasyonu.

- **Muhafazakâr orta-ton pozlama kazancı (`1.0x–2.05x`):** Burst RAW karelerindeki kasıtlı düşük pozlamayı sahnenin 55. yüzdeliğine göre dengeler; yapay gölge kaldırma olmadan yüz ve arka planı vizör parlaklığına getirir.
- **Parçalı parlak alan omuzu (`knee = 0.65`):** `0.65` altındaki gölge ve orta tonlara 1:1 dokunmaz, yalnız pencere/parlama gibi `0.65` üstü alanları yumuşakça sıkıştırır.
- **Filmic kontrast & siyah noktası + canlılık (`1.06x`):** Siyah boyunluk/montta derin siyah ve belirgin 3D yüz hacmi.
- **Gürültü kapılı 3×3 luma mikro keskinleştirme:** Yalnız parlaklık kanalında (`gate 0.012`, `amount 0.40`, `±0.06` sınırlı) saç, kaş ve arma dokusunu kumlanmayı artırmadan netleştirir.

## v1.33.0

Photon Low HDR (doğal işleme) anahtarı ve 16-bit FP16 RAW → Minimal Rust Render motoru (`:vcam-render` v0.1.0).

- **Low HDR (natural) ayarı:** Photon'un kendi aşırı gölge kaldırma ve yerel HDR düzleştirme katmanlarını kısar (`LocalLaplacian2` kapalı, `AutoExposureCurve` `gainMax=1.35`, `target=104`, `whiteApply=0.2`, `adaptiveWhitePoint=false`, `shadows=0.0`). Kapatıldığında Photon varsayılanları temizce geri yüklenir.
- **16-bit FP16 RAW → Minimal Rust Render motoru (`:vcam-render`):** ESD4D birleştirme çıktısındaki 16-bit doğrusal FP16 Bayer RAW verisini doğrudan Rust'ta işler ve Photon `PostPipeline`'ı atlar:
  - IEEE-754 FP16→f32 + çift doğrusal lens gölgeleme (`gainMap`) + beyaz dengesi normalizasyonu
  - Malvar-He-Cutler 5×5 kenar duyarlı Bayer demosaic (RGGB/GRBG/GBRG/BGGR)
  - Kamera renk matrisi (`displayMatrix * sensorToProPhoto`) + renk tonu koruyan yumuşak parlak alan omuzu (yapay gölge kaldırma yok) + tam sRGB OETF + döndürme/aynalama
  - Q98 JPEG + EXIF yazımı ve başarısızlıkta Photon'a güvenli geri dönüş
- **CI:** `build.yml` ve `release.yml` iş akışlarına `aarch64-linux-android` Rust hedefi ve `cargo test` birim testleri eklendi.

## v1.32.1

Ön kamera (VcamPlus LUT v6 + Sam Engine v5): boyutlu iç mekân tonu, cilt rengi düzeltmesi ve gürültü kapılı doku netleştirme.

- Boyutlu iç mekân tonu (`SamTone` v5): ön kamera eğrisi derin siyahlar (`15→7`, `25→13`), doğal yüz gölge modellemesi (`64→48`, `128→111`) ve kontrollü parlak alanlarla (`192→176`) güncellendi; `ISO_FULL 800`, `MIN_STRENGTH 0.60`.
- Gürültü kapılı luma doku netleştirme (`SamTone.apply` Pass 2): yalnız parlaklık (Y) kanalında 3×3 Gauss farkı + ISO'ya bağlı yumuşak gürültü eşiği (`gate 3–5`, `±16` sınırlı, ön `0.45` / arka `0.30`). Düz alanlarda kumlanmayı artırmadan sakal, saç, kaş ve kumaş dokusunu netleştirir.
- Cilt rengi ve gölge düzeltmesi (`VcamPlus` LUT v6): sıcak cilt/turuncu tonlara seçici kırmızı kısma (`0.955`) + hafif mavi denge (`1.020`), dudak/sakal çevresi turuncu leke sönümlemesi, erken parlak alan doygunluk yumuşatması (`HIGHLIGHTS_FROM 0.60`), siyah kumaşta yeşilimsi gölge bastırma (`SHADOW_SATURATION 0.25`) ve daraltılmış `faceLift` eşikleri (`0.68 / 0.48 / 0.32`).
- EXIF Software: `VcamPlus Sam 5`.

## v1.32.0

Sam Engine v3: çift ton eğrisi çakışması kaldırıldı, parlak alan renk koruması, ISO duyarlı sönümleme ve `samfit` EXIF/doku analizi eklendi.

- Tek ton kaynağı (`VcamPlus.writeLook`): Sam Engine açıkken `VcamPlus` kendi ton eğrisini (`FRONT_TONE`/`REAR_TONE`) atlar; arka kamerada ek post-LUT kullanılmaz, ön kamerada yalnız `frontColour` ve yüz kaldırma (`faceLift`) kalır.
- Parlak alan renk koruması (`SamTone` v3): kazanç kanallardan birini 255'in üzerine çıkardığında kanalları ayrı ayrı kesmek yerine piksel hedef parlaklığına (`yOut`) doğru çekilir; parlak gökyüzü ve ciltte ton kayması önlenir.
- ISO duyarlı sönümleme (`SamTone.strengthForIso`, Faz 12.4 başlangıcı): ISO ≤ 400'de eğri tam güçte (`1.0`), ISO 400→3200 arasında logaritmik olarak `0.35`'e iner; yüksek ISO'da gölge gürültüsünün büyümesi engellenir. Rapor EXIF açıklamasında `SamTone=` satırıyla yazılır, EXIF Software `VcamPlus Sam 3`.
- `SamsungColour.end()`: `PhotonEngine.process` sonunda (`finally`) çekim matrisleri temizlenir.
- `tools/samfit/samfit.cpp`: JPEG EXIF'ten `ISO`, pozlama süresi ve `Software` bilgisini okur; düz yamalarda yüksek geçiren gürültü ve ortak kenarlarda keskinlik oranı (`texture`) raporlar (Faz 12.5 ölçüm altyapısı).
- Cihaz testi bekliyor.

## v1.31.1

"NPU denoise test" düzeltildi.

- Test düğmesi `IndexOutOfBoundsException: index=0 out of bounds (limit=0)` veriyordu: `interpreter.run` çıktı tamponunun konumunu sona bırakıyor, `asFloatBuffer()` boş görünüm veriyordu. Okumadan önce `rewind()`. Fotoğraf yolu etkilenmedi.
- Not: `NPU=skipped, noise 0.16-0.18` hata değil. Denoise yalnız gürültü ölçüsü 0.8'i geçince çalışır (temiz fotoğrafa dokunmaz); bu sahneler temiz çıktı.

## v1.31.0

NPU denoise geri geldi, her fotoğraf modunda (S2Engine'siz, bağımsız `:npu-denoise` modülü). Kod `backup-before-revert` dalındaki v1.36.0 işinden alındı.

- Yeni modül `:npu-denoise` (`com.vcam.npu.NpuDenoiser`): NAFNet-SIDD (width32, MIT) LiteRT 1.4.2 ile; Qualcomm QNN delegate Hexagon HTP'de fp16, yoksa GPU. Model derlemede indirilir (`downloadDenoiser`, SHA-256 denetimli) ve APK varlığına girer. 256 px döşemeler, 32 px bindirme.
- `capturer/NpuJpeg.kt`: biten JPEG'i çözer, gürültüyü ölçer (16 px blok, Immerkær Laplace), yalnız gürültülü döşemelere uygular (güç 0.35 + 0.2 × gürültü, en çok 0.85), aynı kaliteyle yeniden kodlar. EXIF özgün JPEG'den, Ultra HDR gain map kaybolursa denoise atılır. 26 MP üstü fotoğraflar olduğu gibi kalır. Yalnız NPU'da çalışır (GPU 12 MP için ~30 s).
- `ImageSaver` bunu CAMERA, Vizör, Photon ve VcamPlus fotoğraflarında çalıştırır. Rapor EXIF açıklamasında `NPU=` satırı.
- Manifest `libcdsprpc.so` bildirir (yoksa QNN `Failed to load skel, error: 4000` verip GPU'ya düşüyordu). APK yalnız Hexagon v79 HTP kütüphanelerini taşır, yerel kütüphaneler kurulumda açılır (`useLegacyPackaging`), `.tflite` sıkıştırılmaz.
- Ayar panelinde "NPU denoise" anahtarı (varsayılan açık, video ve QR modunda gizli). Ağ, kamera açıldıktan 4 s sonra arka planda derlenir (ilk sefer ~1 dk, QNN önbelleği sonra); hazır değilken çekilen fotoğraf denoise'sız gider. Ayrıca ayar sayfasında "NPU denoise test".
- Cihaz testi bekliyor (yalnız S25 Ultra'da doğrulanabilir): log etiketi `NpuDenoiser`, ImageSaver "NPU denoise:" satırı.

## v1.30.0

Gece ve PhotoFoto'da kamera açık kalır: burst Vcam'in kendi Camera2 oturumundan çekilir (11.4a).

- Ayar panelinde "Keep camera open" anahtarı (varsayılan kapalı), yalnız Gece/PhotoFoto'da görünür (Photon ve VcamPlus). Açıkken bu modlarda CameraX bağlanmaz: `capturer/BurstSession.kt` kamerayı Camera2 ile açar, tek oturumda vizör (4:3, en çok 1920 geniş, `MainActivity` içinde PreviewView'ın üstünde ayrı `SurfaceView`) ve RAW akışı (en büyük RAW boyutu, 6 tampon) kurar. RAW yalnız burst istendiğinde dolar.
- Deklanşörde `NightBurst` açık oturumu ödünç alır: kamera açma, ısınma ve CameraX'in kamerayı bırakmasını bekleme yok; pozlama vizörün son karesinden (`previewExposure`), renk matrisi vizörün son geliştirilmiş karesinden. Burst istekleri vizöre de gider, vizör çekim boyunca donmaz ve kamera yeniden bağlanmaz. Burst bitince oturum geri verilir, gelen RAW kareleri atılır.
- Zoom (sıkıştırma, zoom çubuğu, ses tuşları) `CONTROL_ZOOM_RATIO` ile, dokunarak odak ve ölçüm `CONTROL_AF_REGIONS`/`CONTROL_AE_REGIONS` + AF tetikleme ile (odak süresi ayarı geçerli, sonra sürekli odak), pozlama telafisi `CONTROL_AE_EXPOSURE_COMPENSATION` ile, beyaz dengesi seçici oturuma uygulanır.
- Oturumun RAW'ı mantıksal kameradan, bu da yalnız vizör ana lensteyken ana lens. PhotoFoto 0.6x/3x/5x lens seçince ya da vizör 1x-2.5x dışındayken çekim eski yoldan yapılır (oturum kapanır, `NightBurst` kamerayı açar, sonra oturum yeniden açılır). Gece modu zoom kırpmasını eskisi gibi yok sayar.
- Oturum hata verirse ya da başka uygulama kamerayı alırsa o çalışma boyunca CameraX'e dönülür; kamera bir sonraki bırakılışta (uygulama arka plana) yeniden denenir.
- `CamConfig.isZslSupported` CameraX kamerası yokken çökmez.
- Log `BurstSession`: "camera N streaming X ms after the open, viewfinder ..., raw ..."; `NightCapturer`: "zoom Z, burst in session" ya da "camera taken for the burst"; `NightBurst`: "PHOTO in session, preview metered ...", "N frames in X ms".
- Cihazda doğrulanmadı (S25 Ultra testi bekliyor).

## v1.29.0

Samsung'un cihazdaki kamera işleme kütüphaneleri için fizibilite testi (13.1).

- Bulgu (Samsung Kamera 17.0.00.43 kaynağı, bilgi için okundu): Samsung'un normal fotoğrafı "Dynamic Shot". HAL önizleme sonucunda `samsung.android.control.dynamicShotCondition` verir: üst 16 bit mod (`MF_HDR`, `LL_HDR`, `HIFI_MERGE*`, `AI_ISP_*`, `SIE_LLHDR_MERGE`...), alt 8 bit kare sayısı. Uygulama o kadar kare çeker ve kendi düğümleriyle birleştirir (çoklu kare, AI ISP, yerel ton, süper çözünürlük). İşleme kütüphaneleri telefonda herkese açık listede: `/system/etc/public.libraries-camera.samsung.txt`, `/vendor/etc/public.libraries.txt`.
- Ölçüm: HAL bu değeri Vcam'e de gönderiyor (`cmd media.camera watch`, iç mekân gece: `7929859` = mod 0x79 `SIE_LLHDR_MERGE`, 3 kare; `dynamicShotDeviceInfo` 5).
- Termux ön testi (`untrusted_app` alanı): `/system/lib64` kütüphaneleri (`libLocalTM_pcc`, `libMultiFrameProcessing30`, `libSwIsp_wrapper_v1`) yükleniyor, fabrikaları nesne kurup bırakıyor. `/vendor/lib64` kütüphaneleri yürütülebilir dosyanın ad alanına kapalı; uygulamada `<uses-native-library>` ile açılması gerekiyor.
- Manifest 13 Samsung kütüphanesini `<uses-native-library android:required="false">` ile ister (başka telefonlarda kurulum etkilenmez).
- Gelişmiş ayarlarda "Samsung libraries test" düğmesi (yalnız Samsung'da): her kütüphaneyi `dlopen` ile yükler, sürümünü okur, argümansız fabrikasıyla bir motor nesnesi kurar ve bırakır. Görüntü işlenmez. `__*_Create` fabrikalarının bırakma fonksiyonu yok, küçük nesne bellekte kalır. Kod `util/SamsungLibProbe.kt`, `cpp/samsung_probe.cpp` (`libvcamstack`), log `SamsungProbe` (her adımdan önce satır yazar; bir kütüphane süreci düşürürse son satır yerini gösterir).
- Cihazda (S25 Ultra, 2026-12-11): 13 kütüphanenin hepsi yüklendi, motor nesneleri kuruldu ve bırakıldı, çökme yok. Sürümler: `libLocalTM_wrapper` 1.1 (101), `libLocalTM_pcc` ve `libSwIsp_wrapper_v1` 1.0 (100).

## v1.28.0

CameraX 1.7 özellikleri: kesintisiz foto/video geçişi, düşük ışık artırma, ön kamera ekran flaşı, RAW (DNG) kaydı, ağır çekim video.

- Kesintisiz foto/video geçişi (0.6): ayar panelinde "Seamless photo/video switch" anahtarı (varsayılan kapalı). Açıkken CAMERA ve VIDEO modunda Preview, ImageCapture ve VideoCapture tek oturumda bağlanır; iki mod arasında geçiş kamerayı yeniden bağlamaz, vizör donmaz ve bulanık geçiş çıkmaz. Fotoğraf video oturumunun ayarlarıyla çekilir: oran 16:9 (anahtar dokunuşla açılınca foto oranı 16:9'a geçer), Ultra HDR ve Samsung foto tag'leri kapalı, çözünürlük HAL'in video akışıyla birlikte verdiği kadar, EIS açıksa vizör kırpılı. Bağlamadan önce `isSessionConfigSupported` sorulur (mevcut video içi fotoğraf yoklaması). Kamera üçünü birlikte bağlayamazsa ya da bağlama `IllegalArgumentException` verirse her mod eskisi gibi ayrı bağlanır. Foto oranı 4:3 yapılınca da eski yol. Log `CamConfig`: "Photo and video bound together", "Switched to ... without rebinding".
- Düşük ışık artırma (7.4): ayar panelinde "Low light boost" anahtarı (varsayılan kapalı), yalnız kamera `CameraInfo.isLowLightBoostSupported` diyorsa görünür (Android 15+, `CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY`). Her bağlamadan sonra `CameraControl.enableLowLightBoostAsync` ile uygulanır; karanlıkta önizleme, video ve QR taraması parlar, ışık gelince kendiliğinden kapanır. Gece/PhotoFoto (burst önizlemeden ölçüyor) ve Vizör modunda (kareleri fotoğrafın kendisi) uygulanmaz. 30 fps üstünde (60 fps video) CameraX kapatır. Fener açılınca kapanır, fener kapanınca yeniden açılır. Log `CamConfig`: "Low light boost active/inactive/off".
- Ön kamera ekran flaşı: flaşı olmayan ön kamerada flaş düğmesi kapalı ve "Screen flash" arasında geçer (`ImageCapture.FLASH_MODE_SCREEN`). CameraX çekimde `PreviewView` üstünde beyaz katman açar, pencere parlaklığını en üste çeker, pozlamanın oturmasını bekler, sonra çeker. Yalnız CameraX ile çekilen fotoğraflarda (CAMERA modu ve benzerleri); video, Gece/PhotoFoto ve Vizör modunda yok. Kayıtlı ekran flaşı arka kamerada kapalı uygulanır, ön kameraya dönünce geri gelir. Mevcut "Self illumination" (vizör çevresinde sürekli ışık) değişmedi.
- RAW (DNG) kaydı (4.1): ayar panelinde "RAW (DNG)" anahtarı (varsayılan kapalı), yalnız CAMERA modunda ve kamera `OUTPUT_FORMAT_RAW_JPEG` destekliyorsa görünür (S25 Ultra logunda iki kamerada da var). Açıkken ImageCapture RAW + JPEG çeker; `OnImageCapturedCallback` iki kez çağrılır. JPEG eskisi gibi işlenir; RAW kare `DngCreator` ile JPEG'in adıyla `IMG_<tarih>.dng` olarak aynı yere (MediaStore ya da SAF klasörü) yazılır. `DngCreator` karenin çekim sonucunu istiyor, CameraX bunu görüntüyle vermiyor: ImageCapture'a `Camera2Interop` oturum geri çağrısı (`capturer/DngWriter.kt`, `CaptureResults`, son 48 sonuç) eklenir, kare sonucunu sensör zaman damgasıyla bulur (en çok 1.5 s bekler). Yön ve ön kamera aynası EXIF yönü olarak, konum açıksa konum yazılır. RAW açıkken Ultra HDR, ZSL ve en yüksek çözünürlük kullanılmaz. Kesintisiz geçiş oturumunda (fotoğraf video oturumundan) RAW yok. DNG yazılamazsa yalnız log düşer, JPEG kaydedilir. Uygulama galerisi `.dng` dosyalarını listelemez (JPEG'in kopyası görünmesin). Log `ImageSaver`: "DNG saved: ...".
- Ağır çekim video (7.6): video modunda "Slow motion" anahtarı (varsayılan kapalı), yalnız `Recorder.getHighSpeedVideoCapabilities` kamerada yüksek hızlı kayıt bulursa görünür. Açıkken yalnız Preview + VideoCapture `HighSpeedVideoSessionConfig` ile bağlanır, `isSlowMotionEnabled` açık: kayıt yüksek hızda yapılır, 30 fps olarak kaydedilir (120 fps'te 1/4, 240 fps'te 1/8 hız). Kare hızı `CameraInfo.getSupportedFrameRateRanges` ile seçilir: 240'a kadar en yüksek sabit aralık. Kalite kayıtlı video kalitesi değil, yüksek hızın desteklediği en büyük kalite. Ağır çekimde video içi fotoğraf, HDR, 60 fps, EIS ve ön kamera aynası yok; kesintisiz geçiş oturumu kurulmaz. Kamera oturumu reddederse ağır çekim süreç boyunca kapanır, uyarı çıkar, normal kayda dönülür. Log `CamConfig`: "Slow motion: frame rates ..., chose ...", "Slow motion qualities ...".
- Cihazda doğrulanmadı.

## v1.27.1

VcamPlus kameranın renk matrisini gerçekten kullanır: matris burst öncesi ısınma karesinden alınır (11.2, 12.6).

- Sorun (v1.27.0 cihaz testi): her VcamPlus fotoğrafında EXIF `Colour=Photon calculated`, log `SamsungColour: Photon calculated: neutral [...], matrix null`. Kamera rengi hiç uygulanmadı.
- Sebep (`cmd media.camera watch`, burst sırasında canlı döküm): Vcam'in burst kareleri yalnız RAW yüzeyine gidiyor ve HAL bu karelerde `android.colorCorrection.transform` olarak birim matris döndürüyor. Arka kamerada `samsung.android.colorCorrection.transformSwIsp` Vcam'e hiç gelmiyor (ne önizlemede ne burst'te); yalnız `gainsSwIsp` geliyor. Ön kamera izlenmedi. v1.27.0 notundaki "HAL ikisini de Vcam'e gönderiyor" gözlemi yanlıştı. Isınma kareleri (YUV) ise gerçek matrisi taşıyor; örnek arka kamera `[1.53 -0.52 -0.01; -0.37 1.52 -0.16; 0.07 -1.04 1.98]`, satır toplamı 1. İlk ~4 karede matris sıfır.
- `NightBurst` matrisi olan son ısınma karesini (önce lensin kendi sonucu, sonra mantıksal kamera) tutar ve Photon'a verir (`PhotonEngine.Burst.developed`). Burst'te AWB kilitli, yani bu kare burst'le aynı beyaz dengesinde.
- `SamsungColour.begin` seçimi çekim başına bir kez yapar: SW ISP çifti, sonra standart `neutralColorPoint` + `COLOR_CORRECTION_TRANSFORM`; her biri önce burst sonucundan, sonra ısınma karesinden. Beyaz noktası matrisle aynı sonuçtan alınır. EXIF `Colour=camera, warm-up frame` yazar.
- Burst, matrisi olan bir ısınma karesi gelmeden başlamaz (en çok 20 kare). Low latency yolunda (en az 2 kare) bu ~2-3 kare ekler.
- Cihazda doğrulanmadı.

## v1.27.0

VcamPlus RAW'ı kameranın kendi renk ayarlarıyla işlenir: Samsung'un SW ISP beyaz dengesi ve renk matrisi (11.2, 12.6).

- Samsung Kamera 17.0.00.43'ün çözülmüş kodu okundu (kullanıcı kararı; kod kopyalanmadı, yalnız tag adı ve tipi alındı). Samsung uygulaması RAW'dan kendi işlemesi için her sonuçtan iki vendor anahtarı okuyor: `samsung.android.colorCorrection.gainsSwIsp` (RggbChannelVector) ve `samsung.android.colorCorrection.transformSwIsp` (ColorSpaceTransform). HAL tanımı: `0x81430001` float, `0x81430000` rational.
- Cihazda `cmd media.camera watch` ile görüldü: HAL bu iki anahtarı Vcam'e de gönderiyor. Ön kamerada `gainsSwIsp` [1.375, 1, 1, 2.539], standart `gains` [1.354, 1, 1, 2.532], `neutralColorPoint` bunların tersi. Beyaz dengesi Photon'la zaten aynıymış. Fark renk matrisinde: Photon statik kalibrasyondan kendi matrisini hesaplıyor ("calculated"), kamera ise `transformSwIsp` [1.754, -0.297, -0.457; …] kullanıyor.
- Yeni `photon-core/.../SamsungColour.java`: VcamPlus çekiminde Photon'un `Parameters.ReCalcColor`'ı beyaz noktasını `gainsSwIsp`'ten, renk matrisini `transformSwIsp`'ten alır. Bunlar yoksa sonucun standart `neutralColorPoint` + `COLOR_CORRECTION_TRANSFORM`'u, o da yoksa Photon'un hesabı kullanılır. Photon'un "captured color correction transform" yolu (sensör RGB / beyaz noktası, sonra matris) zorlanır. Yama derleme anında (`PatchPhotonSources.useCameraColour`), alt modül değişmez. Yalnız VcamPlus; düz Photon motoru eskisi gibi.
- EXIF açıklamasına `Colour=Samsung SW ISP` (ya da `camera` / `Photon calculated`) satırı eklenir; `ViewfinderColour=` satırı da kalır. Log etiketi `SamsungColour`.
- VcamPlus ön kamera tabloları (v1.17-v1.20, `vcamplus_front_vN.png`) eski matrisle ayarlanmıştı; renk farkını vizör eşlemesi (v1.26.0) kapatır.
- Cihazda doğrulanmadı.

## v1.26.0

VcamPlus rengi vizöre hücre hücre eşlenir: beyaz dengesi ve renk matrisi (11.2).

- Sorun (v1.25.1, kullanıcı): VcamPlus beyaz dengesini ve rengi bozuyor; arka kamerada sarı-yeşil ton, ön kamerada turuncu cilt. Ölçüm (arka, sıcak lamba): beyaz duvar Vcam'de R/G 1.110 B/G 0.802, Samsung'da 1.081/0.887. Ama tüm karenin ortalama rengi ikisinde neredeyse aynı (ln B/G -0.264 / -0.255). v1.24.0 eşlemesi tüm karenin ortalamasını eşliyordu; renkli sahnede bu beyazı nötr yapmıyor.
- `ViewfinderColour` yeniden yazıldı. Fotoğraf ve deklanşör anındaki vizör karesi hücrelere ayrılır (kaba 24, ince 64). Vizörün boş kenarı (önizleme görünümün yalnız bir kısmını doldurur) kırpılır. Fotoğraf vizörün üstüne 8 yönde (4 dönüş x ayna), 0.75-1.4 ölçekte ve küçük kaymalarla yerleştirilir. Log parlaklık korelasyonu en iyi yerleşimi seçer, ince ızgarada iki adımda iyileştirilir.
- Eşleşen hücre çiftlerinden önce beyaz dengesi (nötre yakın hücreler ağırlıklı, aykırıya dayanıklı), sonra 3x3 renk matrisi (doğrusal sRGB, beyaz dengesine doğru ridge, aykırıya dayanıklı) uydurulur. Uydurma parlaklığa bölünmüş renk üzerinden: iki görüntünün farklı ton eğrisi karışmaz, parlaklık ve ton Photon/Sam'de kalır. Kenar hücrelerinin ağırlığı düşer.
- Güvenlik: korelasyon 0.75'ten düşükse, başka yön 0.05'ten yakınsa, 200'den az çift varsa ya da uydurma hatayı azaltmıyorsa fotoğraf kendi rengini korur. Kazanç 0.6-1.65 aralığında, matris girdisi beyaz dengesinden en çok 0.4 uzaklaşır.
- Eşleme raporu EXIF açıklamasına yazılır (`ViewfinderColour=...`: yön, ölçek, korelasyon, çift sayısı, kazançlar, hata önce/sonra, matris, süre). Log etiketi yine `ViewfinderColour`.
- Telefondaki çiftlerle C++ prototipte denendi (çözünürlük 1/4): arka VcamPlus + Samsung karesinde duvar R/G 1.077 B/G 0.887 oldu (Samsung 1.081/0.887). Ön VcamPlus + Vizör modu karesinde cilt ve beyazlar vizöre yaklaştı, hata 0.124'ten 0.081'e indi. Farklı sahneli çift reddedildi (korelasyon 0.65). Prototipte arama ve uydurma ~120-150 ms.
- Cihazda doğrulanmadı. Java'ya taşınmış hali yalnız CI'da derlendi.

## v1.25.1

Sam Engine: düşük ışıkta bozulan ön kamera fotoğrafları düzeldi (eğri sürümü 2).

- Sorun (v1.25.0, ön kamera, loş oda, ISO 340-910): yüzde lekeler büyüyordu, siyah kazağın dokusu kayboluyordu. İlk ön eğri Vcam parlaklığı 54 ile 70 arasında 2.5 kat dikti. Bu, birleştirmenin loşta bıraktığı gürültü lekelerini büyütüyordu. Gölgeyi de fazla koyultuyordu (36 → 20). Aynı sahnenin Samsung fotoğrafında (`20261211_183624`) Vcam 38 için Samsung 30; eğri 21 veriyordu.
- Ön eğri yeniden uyduruldu. Veri: 3 sıcak lamba sahnesi ve bu loş sahne. Sam eğrisi ölçümden önce geri alındı. Her şeyi koyu veren loş oda sahnesi (`175533`) dışarıda kaldı: orada fark pozlamadan geliyor, ton eğrisinden değil (12.4). Her sahne yalnız ötekilerden uydurulan modelle ölçüldüğünde ΔE 2.1-2.8 (önce 2.2-3.0). Loş sahnede eğrisiz 3.9, v1 3.1, yeni eğri 2.4.
- Ölçülen noktaların köşegenden farkı 1-2-1 yumuşatılır, uçlar kalır (`SamTone.smoothed`). En dik eğim önde 1.75'ten 1.33'e, arkada 1.88'den 1.44'e iner. Bunun bedeli çiftlerde ortalama renk hatasında en çok +0.2.
- EXIF Software artık "VcamPlus Sam 2".
- Cihazda doğrulanmadı. Telefondaki fotoğrafın v1 eğrisi geri alınıp v2 uygulandığında yüz ve kazak kesitlerinde leke büyümüyor. Photon'un ISO 900'deki kendi gürültü azaltma lekeleri eğrisiz fotoğrafta da var.

## v1.25.0

Sam Engine'in ilk uygulama adımı (12.3) ve EXIF'in her fotoğrafta kalması.

- Sam Engine 12.3: ayarlar panelinde "Sam Engine" anahtarı (varsayılan kapalı). Yalnız VcamPlus motoru açıkken Gece ve PhotoFoto'da görünür. Açıkken VcamPlus fotoğrafı, JPEG'e kodlanmadan hemen önce, vizör rengi eşlemesinden sonra, kamera tarafının ton eğrisinden geçer (`photon-core/.../SamTone.java`, `PhotonEngine.beforeEncode`). Eğriler `samfit fit` ölçümünden: Vcam parlaklığı (Y) karşılığında Samsung parlaklığı. Ön kamerada gölge koyu, parlak alan açık. Arka kamerada orta ton ve parlak alan açık. Ölçülen noktalar siyahtan beyaza tekdüze bir kübikle birleşir; eğride kırık yok. samfit'in modeli gibi üç kanal aynı kazançla çarpılır: parlaklık değişir, renk tonu kalır. Beyaz dengesi ve renk matrisi yok (12.2: matris katkısız, beyaz dengesi sahneye bağlı, 12.4).
- Eğriler yalnız sıcak lamba sahnelerinden (ön 4, arka 2). Gün ışığında ve loşta doğru olup olmadığı bilinmiyor.
- EXIF Software alanı: anahtar açıkken "VcamPlus Sam 1" (sondaki sayı eğri sürümü, `SamTone.VERSION`), kapalıyken "VcamPlus".
- Log etiketi `SamTone`: taraf, eğri sürümü, süre.
- Cihazda doğrulanmadı. Doğrulama: aynı sahne Samsung Kamera ile ve anahtar açık Vcam ile çekilir, `samfit` ton ve ΔE'ye bakılır (`docs/sam-engine.md`).

- "Remove EXIF data after capture" ayarı kaldırıldı. Fotoğraflar EXIF'i hep taşır: çekim zamanı ve saat dilimi, kamera, pozlama, ISO, lens, Photon/VcamPlus motor bilgisi ve "Software" alanı. Sam Engine ölçümü (12.4) pozlama bilgisine ihtiyaç duyuyor. Konum etiketi ayrı ayar olarak kalır. Başka uygulama için çekimde (`IMAGE_CAPTURE`) fotoğraf eskisi gibi EXIF'siz döner. Ultra HDR'de EXIF yazımı gain map'i bozarsa kameranın kendi baytları kaydedilir. Ayarı açık çekilmiş eski fotoğraflarda galeri tarihi yine dosya sisteminden okur.

- Sam Engine 12.2 (sürüyor): `samfit fit SAHNE1.csv SAHNE2.csv ...` bir kamera tarafı için beyaz dengesini sahne başına, ton eğrisini ve griyi koruyan 3x3 matrisi sahneler arası ortak uydurur. Her sahne yalnız öteki sahnelerden uydurulan modelle ölçülür. Sıcak lamba verisiyle ilk sonuç: matris katkısız, fark beyaz dengesi ve tondan geliyor; ön ve arka ton eğrisi `docs/sam-engine.md`'de. Diğer ışıklarda veri yok. Uygulama değişmedi.

- Sam Engine (Faz 12) başladı. 12.1: ölçüm aracı `tools/samfit/samfit.cpp` (Termux'ta derlenir, Gradle'a girmez). Aynı sahnenin Samsung Kamera ve Vcam fotoğraflarını hizalar (ölçek, dönme, ayna), iki fotoğrafta da düz olan yamaları eşler, iki çekim arasında hareket edenleri ayıklar. Ton eğrisini, gri yüzeyde beyaz dengesini, renk tonu başına doygunluğu ve ton kaymasını, ΔE'yi (ham ve global ton + 3x3 matris sonrası) yazar; `--samples` yamaları CSV'ye, `--view` hizalamayı görüntüye yazar. Çekim kuralı ve ilk ölçüm `docs/sam-engine.md`'de. Uygulama değişmedi.

- Geliştirme ortamı: proje skill'leri `.claude/skills/` altında repoya eklendi; `CLAUDE.md` bunları yalnızca gerektiğinde yüklemeyi söylüyor. Uygulama değişmedi.
- Kod haritası `docs/index.md` eklendi; `CLAUDE.md` mimari bölümü güncellendi (burst yolu, `CamConfig` boyutu).
- Çalışma kuralı: sohbet başına tek iş; biten iş commit ve push edilir, sonraki işten önce `/clear`.
- Çalışma kuralı: telefon root'lu (KernelSU); ajan `su -c` ile logcat, dumpsys, am, input çalıştırabilir. Yıkıcı komuttan önce sorar.

## v1.24.0

VcamPlus (Gece ve PhotoFoto, ön ve arka kamera): fotoğrafın rengi vizördeki renge çekilir.

- Sorun: VcamPlus fotoğrafları vizöre göre sarımtırak yeşil görünüyordu. Son arka kamera karesinde beyaz yüzeyler nötrdü (R/G ~1.00, B/G 0.97-1.02). Yani fark bariz bir beyaz dengesi hatası değil, kameranın kendi renk işlemesiyle Photon'unki arasında.
- Deklanşör anındaki vizör karesi (`MainActivity.lastFrame`) motora verilir. Photon fotoğrafı render ettikten sonra, JPEG'e kodlamadan önce, iki görüntü 64 hücreye bölünüp doğrusal ışıkta ortalanır. Vizörün gürültüsü ve iki görüntü arasındaki küçük kayma bu yüzden hesaba girmez.
- Hücrelerin ortalama ln(R/G), ln(B/G) farkı beyaz dengesi kazancını verir (en çok ~0.67x-1.5x). Ortalama renk yayılımı oranı doygunluğu verir (0.8-1.25). İkisi tek bir 3x3 doğrusal sRGB matrisi olur. Gri tonlar parlaklığını korur, ton ve HDR Photon'da kalır.
- Karanlık (sRGB ~28 altı) ve patlamış hücreler sayılmaz. İki görüntüden birinde hücrelerin %15'inden azı kullanılabilirse fotoğraf kendi renginde kalır.
- Photon kaynağı değişmez. `PatchPhotonSources`, derlemede `NativeFrame.basePixels()` ekler ve `HdrxProcessor` kodlamadan önce `PhotonEngine.beforeEncode` çağırır. Bu adım başarısız olursa fotoğraf kendi rengiyle kaydedilir.
- Log etiketi `ViewfinderColour`: hücre sayıları, R/B kazancı, doygunluk, süre.
- Cihazda doğrulanmadı.

## v1.23.0

VIEWFINDER (Vizör) modunda düşük ışıkta doku. Renk ve ton değişmedi.

- Sorun (v1.22.0, ön kamera, loş oda): sakal ve saç lekeli, "suluboya" gibi; CAMERA modunda tek tek kıl görünüyor. 1:1 kesitte çift kenar yok, yani sebep hizalama değil: kameranın vizör akışındaki gürültü azaltma ince dokuyu siliyor.
- Kareler çekilirken (AE/AWB kilidiyle birlikte) kameranın gürültü azaltması `NOISE_REDUCTION_MODE_MINIMAL` olur. S25 Ultra HAL'i OFF, FAST, HIGH_QUALITY, MINIMAL ve ZSL modlarını sunuyor. Kenar keskinleştirmesi kameranın kendi ayarında kalır. Vizör yalnız çekim anında biraz kumlu görünür.
- Gürültüyü artık birleştirme siler. Her karenin gürültüsü referansla farkından ölçülür (farkların 25. yüzdeliği). Tam ağırlık ve sıfır ağırlık eşikleri bu gürültüyle büyür: fark sapmasının 1 ve 3 katı, en az 6 ve 18, en çok 64. İyi ışıkta eşikler eskisi gibi 6 ve 18 kalır.
- Keskinleştirme, birleştirmeden sonra kalan gürültüyü büyütmez. Piksel başına eşik, kalan gürültünün 1.2 katı ya da 3'tür (hangisi büyükse). Az karenin birleştiği yerde (hareket) eşik büyür.
- Kare sayısı 4'ten 6'ya çıktı.
- Log satırına (`ViewfinderStacker`) kare başına gürültü eklendi: `dx,dy/birleşme%/gürültü`.
- Telefonda sentetik test (12 MP, 6 kare, bilinen kaymalar): gürültü tahmini σ 6.0 için 6.02. Düz alanda kalan gürültü σ 6'da 3.79'dan 2.90'a, σ 10'da 9.49'dan 4.84'e indi. σ 2'de sonuç v1.22.0 ile aynı. Doku kontrastı değişmedi. Bitirme yaklaşık 60 ms uzadı.
- Cihazda henüz doğrulanmadı. HAL'in MINIMAL modunu vizör akışına uyguladığı cihazda görülmeli.

## v1.22.0

VIEWFINDER (Vizör) modunda netlik. Renk ve ton değişmedi.

- Çözünürlük: analiz akışı vizör oranındaki en büyük YUV boyutunu alır (`HIGHEST_AVAILABLE_STRATEGY`). Sabit hedef boyut yok, bu yüzden 4:3 sensörlü kamera daha küçük bir boyuta düşmez. Bağlantıda logcat'e kameranın en büyük 3 YUV boyutu ve seçilen boyut yazılır.
- Hizalama: 1/8 ve 1/2 kademeleri kalır. Son kademe tam çözünürlükte ±2 piksel. Bu kademe merkezde 512x512 ve çevrede 4 adet 256x256 yamaya bakar, telefon hafif döndüğünde konu öncelik alır. Tek sayılı kaymada renk (kroma) yarım örnek kaydırılır, eskiden 1 luma piksel kayık kalıyordu.
- Birleştirme: sert eşik 22 yerine sürekli ağırlık. Fark 6'ya kadarsa tam ağırlık, 6 ile 18 arasında doğrusal azalır, 18 ve üstünde sıfır. Hafif kaymış saç, sakal, kirpik kenarları artık ortalamaya girmez; referans karenin keskinliği kalır. Kroma, 2x2 luma bloğunun ağırlık ortalamasını alır.
- Kare sayısı 5'ten 4'e indi: elin sabit kalması gereken süre kısaldı.
- Keskinleştirme yalnız luma'ya (Y) uygulanır, U ve V'ye dokunulmaz. Yöntem: 3x3 Gauss ile unsharp mask, eşik 3 (düz alanda kumlanma geri gelmez), güç 0.35, en çok ±18 (kenarda hale oluşmaz).
- "Natural processing" bu modda yok sayılır. Kameranın kendi kenar ve gürültü ayarı kalır.
- JPEG Q97 bir kez kodlanır. Kayıt sırasında yeniden boyutlandırma veya yeniden sıkıştırma yapılmaz.
- Her çekimde tek log satırı, etiket `ViewfinderStacker`. İçerik: boyut, kare sayısı, kare başına kayma ve birleşme oranı, `shutterMs`, `captureMs`, `mergeMs`, `jpegMs`.
- Telefonda sentetik test geçti: bilinen kaymalar tam bulundu, tek sayılı kaymada kroma hatası en çok 1, düz alanda keskinleştirme sıfır. 12 MP'de 4 kare toplam 173 ms sürdü (kare başına 35 ms, bitirme 58 ms).
- Cihazda henüz doğrulanmadı.

## v1.21.0

- Yeni VIEWFINDER (Vizör) modu: fotoğraf vizörün kendi karelerinden yapılır, renk ve ton ekranda görünenle aynı kalır. Üretici fotoğraf işlemesi (HDR, aşırı keskinleştirme) devreye girmez. Ön ve arka kamerada çalışır.
- Ardışık 5 kare hizalanıp birleştirilir. Bu, el titremesini düzeltir ve kumlanmayı azaltır. Hareket eden yerler birleştirmeye girmez, böylece hayalet iz oluşmaz.
- Çözünürlük vizör oranına göre seçilir: 4:3'te 4000x3000, 16:9'da 3840x2160. Kamera bu boyutu vermezse en yakın küçük boyut kullanılır.
- Çekim süresince pozlama ve beyaz dengesi kilitlenir. Ön kamera aynası mevcut "save as previewed" ayarına uyar ve piksele uygulanır, EXIF'e değil.
- Yeni yerel kütüphane `libvcamstack`, kaynağı `app/src/main/cpp/`. Telefonda sentetik testte gürültü 6.0'dan 2.8'e indi, kaymalar tam bulundu. 12 MP'de kare başına 10 ms sürdü.
- Cihazda henüz doğrulanmadı. Logcat etiketleri: `ViewfinderStack`, `ViewfinderStacker`.

## v1.20.0

- VcamPlus ters ışık: cihazda yüz algılama ve gölge kaldırma doğrulandı (yüz parlaklığı 67'den 112'ye). Kaldırılan ciltteki kırmızılık azaltıldı, siyahların solması giderildi.
- Düzgün ışıktaki görünüm değişmedi (cihazda Samsung ile örtüştü).
- Bu iki düzeltme cihazda henüz doğrulanmadı.

## v1.19.0

VcamPlus ön kamera, telefonda ayar denemeleri ve stok Samsung karşılaştırmasıyla:

- v1.17.0 ve v1.18.0 ayarları kötüleştirmişti: düzgün ışıkta yüz parlaklığı 138 (tablosuz 162, Samsung 148), cilt turuncuya kayıyor, siyahlar eziliyor (en koyu %1: 0, Samsung 8). Lambalı sahnede yüz 69 (Samsung 128).
- Renk tablosu sadeleştirildi: hafif ton eğrisi, çok az renk değişikliği. Sıcaklık kaydırma, dudak ve gölge cilt düzeltmeleri kaldırıldı.
- Yerel kontrast ayarı Photon'un kendisine geri döndü.
- Yüze göre parlaklık: kamera yüz bulursa, yüzün ışığı kadrajınkinin altındaysa gölge ve orta tonlar kademeli olarak kaldırılır.
- Arka kamera profili değişmedi.
- Cihazda henüz doğrulanmadı.

## v1.18.0

VcamPlus ön kamera, v1.17.0 çekimi ile stok Samsung'un aynı sahnesinden ölçülerek:

- Siyahlar artık ezilmiyor: en koyu %1'in parlaklığı 3 idi (Samsung 10), hesapta 9. Kazak örgüsü ve göz içi okunur kalır.
- Gölgedeki cilt (çene altı, boyun) zeytinimsi tondan şeftaliye kaydırıldı; gölge renk soldurma artık cilde uygulanmaz.
- Dudak ve yumuşak kırmızılar daha az doygun.
- Parlak alanlarda (alın, pencere ışığı) renk beyaza doğru kademeli solar.
- Renk lekesi gürültüsü ve keskinleştirme değişmedi: ölçümde renk lekesi Samsung'dan az.
- Yüz öncelikli pozlama eklenmedi (ROADMAP 11.6).
- Arka kamera profili değişmedi.
- Yeni görünüm mevcut çekim üzerinde hesaplandı; cihazda henüz doğrulanmadı.

## v1.17.0

- Normal fotoğraf modu: ayar panelinde "Lock white balance" anahtarı. Otomatik beyaz dengesini o anki değerde kilitler. Kaydedilmez; kamera, lens yönü veya mod değişince kapanır.
- VcamPlus ön kamera profili, cihazdaki aynı sahne çekimlerine göre (VcamPlus, Photon, stok Samsung):
  - Cilt: soğuk-pembe eğilim azaltıldı, hafif sıcak tarafa çekildi (genel doygunluk kısması çok azaltıldı, ciltte mavi biraz kısıldı).
  - Yüz gibi parlak orta tonlar bir miktar koyulaştırıldı.
  - Siyah noktası biraz aşağı çekildi; koyu bölgelerde yeşilimsi renk soldurulur.
  - Orta ölçek yerel kontrast: Photon'un `LocalLaplacian2` filtresinde detail 0.2 yerine 0.3, highlights/shadows 0 yerine 0.5.
- Arka kamera profili değişmedi. Ön ve arka kameranın ayrı profilleri var.
- Yeni ön kamera görünümü mevcut fotoğraflar üzerinde hesaplandı (yerel kontrast hariç); cihazda henüz çekimle doğrulanmadı.

## v1.16.0

- Yeni motor: **VcamPlus** (Ek ayarlar > Engines > "VcamPlus", varsayılan kapalı; değişince önbellek silinir, uygulama yeniden başlar). PhotonCamera motorunun birleştirme ve render hattını kullanır (`photon-core`, `VcamPlus.java`), Gece ve PhotoFoto'da Photon'un yerine geçer. "VcamPlus Test" düğmesi motoru ve renk tablolarını denetler.
- Hız: kamera CameraX'ten beklemeden devralınır, ışık önizlemeden ölçülür; PhotoFoto 6-10 kare (Photon 8-15), gece 12 kare ve en çok 1/8 s (Photon 15 kare, 1/3 s). İşleme kamera kapanmayı beklemeden başlar (Photon için de). Çekim biter bitmez vizör geri gelir ve bir önceki fotoğraf işlenirken yeniden çekilebilir.
- Renk, ön kamera: yeşilimsi sapma giderildi, gölgeler derinleştirildi, cilt ve yumuşak renklerin doygunluğu azaltıldı. Değerler aynı sahnede stok Samsung fotoğrafıyla yamalar ölçülerek seçildi. Arka kamerada yalnız gölgeler hafifçe derinleşir, renkler Photon'unki. Düzeltme render hattının sonunda bir renk tablosu (LUT) olarak uygulanır, süre eklemez.
- VcamPlus fotoğraflarının EXIF yazılım alanı "VcamPlus".
- Kare sayısı azaldığı için karanlıkta Photon'a göre daha fazla gren beklenir. Süre ve görüntü gerçek cihazda henüz doğrulanmadı.
- Vcam Engine (Rust) ve VCam Engine+ (C++) projeden kaldırıldı: cihazdaki fotoğraflarda başarısız bulundu (kullanıcı kararı). `vcam-engine` modülü, "Vcam Engine" ve "VCam Engine+" anahtarları, "Vcam Engine test" düğmesi ve CI'daki Rust/C++ adımları gitti. Gece ve PhotoFoto yine PhotonCamera motoruyla işlenir. Ön kamerada Photon için 1/30 s poz sınırı kaldı.

## v1.15.0

Cihazdaki ilk karşılaştırma çekimlerine göre: VCam Engine+ fotoğrafları vizöre ve stok kameraya göre aşırı parlak, soluk ve yumuşaktı, gece gölgeleri mora kaçıyordu; ön kamerada bulanıklık vardı.

- VCam Engine+ artık deklanşör anındaki vizör karesinin parlaklığını, kontrastını ve renklerini fotoğrafa taşır (eğimi sınırlı ton eğrisi, renk ortalaması ve doygunluk eşlemesi). Gece modunda vizör çok karanlıksa gölgeler bir miktar açılır. "Vcam white balance" açıksa yalnız tonlar eşlenir.
- Mor gölgeler: siyahın altındaki gürültü artık sıfıra kırpılmaz; çok karanlık bölgelerde renk griye çekilir.
- Daha yumuşak yerel ton eşleme (pozlama kaynaştırma aralığı daraltıldı), vizör yoksa kameranın pozlamasına daha yakın kalınır.
- Doku: hizalama artık piksel altı (frekans uzayında faz kaydırma), gündüz uzamsal gürültü azaltma hafifletildi, keskinleştirme güçlendirildi.
- Ön kamerada burst pozu en çok 1/30 s (gece: Vcam 1/15, Photon 1/10); önceden ~1/16 s idi ve el/yüz hareketi bulanıklık yapıyordu. Photon motorunu da kapsar.
- Bu sürümdeki görüntü değişiklikleri sentetik testlerle denetlendi; gerçek kamerada henüz doğrulanmadı.

## v1.14.0

- VCam Engine+ çekirdeği (saf C++, `vcam-engine/src/main/cpp/plus/`): gri piramitte kabadan inceye parça hizalama; HDR+ makalesindeki (Hasinoff ve ark., 2016) frekans uzayı birleştirme (16x16 karo FFT, zamansal Wiener, kalan gürültüye göre uzamsal Wiener); yönlü demosaic; pozlama kaynaştırma ile yerel ton eşleme; kenar korumalı renk gürültüsü azaltma; hale sınırlı unsharp mask. Çok çekirdek, NEON'a vektörleşen döngüler (`-O3 -ffast-math -fno-finite-math-only`). `timothybrooks/hdr-plus` (MIT) başvuru olarak incelendi, kodu kopyalanmadı.
- Ölçüm (S25 Ultra, sentetik 8 kare): birleştirilmiş görüntü Rust motorundan 2.8-3.2 dB daha temiz (ör. iç mekân 40.3 dB / 37.5 dB). 12 MP 15 kare: birleştirme 2.0 s, son işleme 1.7 s. CI'da `src/test/cpp/bench.cpp` kalite testini koşar.
- Ek ayarlar > Engines > "VCam Engine+" anahtarı (varsayılan kapalı; değişince önbellek silinir, uygulama yeniden başlar). Açıkken Gece ve PhotoFoto bu motorla işlenir, diğer motorların yerine geçer. Çekim planı ve RAW kare yolu Vcam Engine ile aynı. "Vcam Engine test" artık Engine+ sonucunu da gösterir. Gerçek kamerada henüz doğrulanmadı.

## v1.13.1

- Vcam Engine: RAW kareler birleştirilir birleştirilmez bırakılır. 12 MP 15 karelik çekimde işleme sırasındaki bellek tepe değeri ~360 MB düşer; az RAM'li cihazlarda çökme riski azalır.
- Vcam Engine fotoğraflarına EXIF: üretici, model, pozlama süresi, ISO, diyafram, odak uzaklığı, `Software` = "Vcam Engine <sürüm>", açıklama alanında motorun raporu (kare sayısı, referans kare, beyaz noktası, pozlama düzeltmesi, süreler). "Remove EXIF data after capture" açıksa silinir.

## v1.13.0

- Vcam Engine fotoğraf işliyor: ek ayarlar > Engines > "Vcam Engine" anahtarı (varsayılan kapalı; değişince önbellek silinir, uygulama yeniden başlar). Açıkken Gece ve PhotoFoto burst'ü Photon yerine Vcam Engine ile işlenir. Photon motoru yüklenmez, Vulkan ve arm64 gerekmez: RAW veren her Bayer sensörlü cihazda çalışması hedefleniyor.
- Hat (Rust, tüm çekirdeklerde): en net referans kare (ilk 3'ten), bütün karenin kayması sonra 32x32 piksellik parçalar halinde hizalama, gürültü modeline göre ağırlıklı birleştirme (hareket eden yerlerde hayalet yok), lens gölgesi haritası, beyaz dengesi (kameranınki ya da "Vcam white balance" açıksa kendi tahmini), Malvar-He-Cutler demosaic, kameranın renk matrisi, kenar korumalı yerel ton eşleme (gölgeler açılır, parlaklar bastırılır, doku korunur), kroma gürültü azaltma, gürültü eşikli keskinleştirme. Gece ve fotoğraf için ayrı ayar seti.
- Vcam Engine'de "Enhanced dynamic range" yok (tek pozlamalı birleştirme); anahtar gizlenir.
- Gece/PhotoFoto burst kodu motordan bağımsız (`BurstEngine`): Photon yolu aynı kaldı.
- "Vcam Engine test" artık tam hattı da çalıştırıp süresini gösterir.

## v1.12.0

- Vcam Engine, ilk adım: yeni `:vcam-engine` modülü. Çekirdek Rust'ta (bağımlılıksız; burst hizalama ve birleştirme, beyaz dengesi, demosaic), Android'e C++ JNI katmanıyla bağlanır. GPU istemez, arm64-v8a, armeabi-v7a ve x86_64 için derlenir. Henüz çekimde kullanılmıyor.
- Ek ayarlarda "Vcam Engine test" düğmesi ("Photon engine test"in altında): sentetik 8 karelik bir burst'ü motordan geçirir; gürültü kazancını (dB), beyaz dengesi hatasını, süreleri ve işlemci özelliklerini gösterir.
- Ek ayarlarda "Engines" bölümü ve "Photon Engine" anahtarı (varsayılan açık). Kapalıyken Gece ve PhotoFoto gizlenir, Photon motoru hiç yüklenmez. Anahtar değişince onay sorulur, önbellek silinir ve uygulama yeniden başlar.
- `docs/hardware.md`: Gece/PhotoFoto ve Samsung tags'in hangi donanımda çalıştığı.

## v1.11.0

- "Samsung tags" anahtarı (ayarlar, yalnız Samsung cihazlarda, fotoğraf ve video modunda görünür; varsayılan kapalı). Açıkken:
  - Video: 60 fps için Samsung yolu (vendor tag'ler, 20/90 kamera id tercihi), 4K60 burada açılıyordu. Kapalıyken 60 fps yalnız standart CameraX yoluyla istenir. 4K60 kullananlar anahtarı açmalı.
  - Fotoğraf (CAMERA modu): kameranın listelediği Qualcomm çok kare oturum tag'leri `enableMFNR` (çok kareli gürültü azaltma) ve `enableQLL` (düşük ışık) açılır. Hangilerinin açıldığı bir kez mesajla gösterilir; kamera oturumu reddederse tag'ler kapanır ve standart fotoğrafa dönülür.
  - Kapalıyken kameraya yalnız standart CameraX istekleri gider.

## v1.10.0

- Gece ve PhotoFoto'da "Vcam white balance" anahtarı (varsayılan kapalı): beyaz dengesi kameranın tahmini yerine Vcam'in RAW kareden yaptığı hesapla belirlenir ("shades of gray": her rengin 6-norm ortalaması; patlamış, çok karanlık pikseller ve kare kenarı hariç). Yeşil-mor kayma tamamen, sarı-mavi sıcaklık dörtte üç oranında düzeltilir; sokak lambası ışığı biraz sıcak kalır. Yalnız beyaz dengesi Auto iken çalışır.

## v1.9.0

- Gece ve PhotoFoto'da deklanşörden fotoğraf işlenene kadar vizörde hareketli bulanıklık animasyonu: donmuş kare hafifçe yakınlaşıp daire çizerek kayar, bulanıklık nefes alır gibi artıp azalır. İşleme bitince canlı önizleme açılır. Bu çekimlerde siyah deklanşör flaşı gösterilmez.
- Gece ve PhotoFoto'da "Low latency" anahtarı (varsayılan kapalı, normal davranış değişmez): kamera CameraX'ten beklemeden devralınır (CameraX kapatmadan önce ~1 s bekletiyordu), ışık ölçümü önizlemeden alınır, ısınma 6 yerine en az 2 kare. Hızlı açılış başarısız olursa çekim bir kez eski yoldan tekrarlanır.

## v1.8.0

- PhotoFoto'da "Enhanced dynamic range" anahtarı (ayarlar, yalnız PhotoFoto'da görünür, varsayılan kapalı): PhotonCamera'nın "Normal" bracketing'i gibi her üç kareden biri 4 kat ışık alır (sensör izin verdikçe daha uzun pozlama, yoksa daha yüksek ISO). Photon motoru gölgeleri bu karelerden alır: karanlık bölgelerde daha az gürültü, daha çok detay. Çekim biraz uzar.

## v1.7.0

- PhotoFoto ön kamera: fotoğraf "Save image as previewed" ayarına göre aynalanır. Önceden Photon motoru aynalıyor, Vcam bir kez daha çeviriyordu; sonuç aynasız çıkıyordu.
- PhotoFoto yakınlaştırma (arka kamera): 3x ve 5x'te kare doğrudan o telefoto lensten çekilir, ultra genişte (0.6x) ultra geniş lensten. Ara oranlar (ör. 2x, 10x) en yakın kısa lensin RAW karesinden ortası kırpılarak yapılır. 1x eskisi gibi. Ön kamerada yakınlaştırma kırpmadır.
- PhotoFoto pozlama süresi sınırı yakınlaştırmayı ve optik sabitlemeyi hesaba katar: uzun odakta titreme bulanıklığı azalır.

## v1.6.0

- Yeni PHOTOFOTO modu (ön ve arka kamera): PhotonCamera'nın fotoğraf modu. Işığa göre 8-15 RAW kare çekilir, Photon motoru birleştirir. Pozlama Photon'daki gibidir: elde en fazla 1/15 s, çok karanlıkta daha uzun. Fotoğraflar 4:3, yakınlaştırma uygulanmaz.
- Gece ve PhotoFoto ortak burst yolunu kullanır; uyarı ve hata metinleri iki mod için genelleştirildi.

## v1.5.8

- Fotoğraf ve gece modunda beyaz dengesi seçimi (Auto, Daylight, Cloudy, Fluorescent, Incandescent). Uygulama yeniden açılınca Auto'ya döner.
- Fotoğraf modunda "Natural processing" anahtarı: kameranın keskinleştirmesi kapanır, gürültü azaltma en aza iner (daha az yapay, daha grenli). Varsayılan kapalı.

## v1.5.7

- Gece geri sayımı deklanşör düğmesinin üzerinde. v1.5.6'daki sayaç bulanık önizleme katmanının altında kaldığı için görünmüyordu.

## v1.5.6

- Gece çekiminde, önizleme geri gelene kadar ekranda geri sayım gösteriliyor.

## v1.5.5

- Gece çekimi hızlandı: 15 kare artık CameraX'ten tek tek değil, sensöre tek seferde isteniyor (hedef: ~18 s yerine ~5 s). Çekim sırasında önizleme donar, kareler alınır alınmaz geri gelir.
- Gece çekiminde odak önizlemedekiyle aynı kalır.

## v1.5.4

- Açılış hızlandı: kamera artık cihaz uzantılarının sorgulanmasını beklemeden başlıyor (S25 Ultra'da ilk açılışta ~1.1 s).
- Açılışta kameranın bazen iki kez kurulması düzeltildi.
- Uygulamaya geri dönünce kamera artık iki kez değil bir kez kuruluyor (~0.3 s).

## v1.5.3

- Night mode: dark scenes came out nearly black. The burst used the camera's auto exposure (a short shutter at very high ISO); it now uses PhotonCamera's night exposure, with a shutter of up to 1/3 s and a lower ISO.
- Night mode: 15 frames instead of 8. One more frame is shot first to measure the scene, so capture takes a few seconds; hold the phone still until the processing message appears.
- Not verified on a device yet. There is still no gyro data, so a shaky first frame can soften the result.

## v1.5.2

- Night mode: photos came out grey. PhotonCamera's settings defaults were never written inside Vcam, so saturation was 0, the sensor colour layout was forced to RGGB and noise reduction was off. The defaults are written when the engine starts.
- Colour, brightness and noise are not verified on a device yet.

## v1.5.1

- Night mode: fixed "HdrX Processing Failed" on every shot. The engine tried to read colour values from PhotonCamera's own preview, which does not exist inside Vcam; the values of the captured frames are used now.
- Night mode: the engine's noise model now gets the number of frames in the burst (it was zero).
- Still not verified on a device.

## v1.5.0

First version of night mode through the PhotonCamera engine. Not yet verified on a device.

- A "Night" tab appears on cameras that can capture RAW and have no vendor night extension (arm64 only; not in lock screen or capture-for-another-app sessions).
- The shutter takes 8 RAW frames, which PhotonCamera's HDRX pipeline aligns, merges and renders to one JPEG. Hold the phone still until the processing message appears.
- Night photos are 4:3, at 1x zoom, without flash and without Ultra HDR. Exposure is the camera's own auto exposure; there is no longer-exposure bracketing yet.
- If processing fails, a dialog offers the details to copy.

## v1.4.0

PhotonCamera engine is now inside the app. It does not process photos yet: this release only checks that it starts on the device.

- New button at the bottom of More settings: "Photon engine test". It loads the native libraries, compiles the Vulkan pipelines and shows the result. Not shown in lock screen sessions.
- New entry point `com.vcam.photon.PhotonEngine` (`init`, `awaitReady`, `selfTest`, `process`). `process` merges a RAW burst with Photon's HDRX pipeline; nothing calls it yet.
- The APK grows from about 3 MB to about 73 MB (Photon models, shaders and native code). The engine runs only on arm64.
- License changed to GPL-3.0-or-later (`LICENSE`, `NOTICE.md`); the GrapheneOS Camera MIT text moved to `third_party/GrapheneOS-Camera.LICENSE`.
- PhotonCamera added as the git submodule `photon/` (fork `serdarkavri/PhotonCamera`, branch `dev`), built by the modules `:photon-core` and `:photon-circularbar`.

## Rollback to v1.3.3

The v1.3.4 (two-stream 60 fps session) and v1.3.5 (30 fps fallback) changes were reverted at the owner's request. The code is the v1.3.3 code again.

## v1.3.3

- 60 fps camera choice falls back to the main physical lens (`56`, rear) or the wide front sensor (`3`) when the ProVisual ids (`20`, `90`) are not usable. The 60 fps message now lists every camera id CameraX can use, which shows at a glance whether the Samsung ids are visible without root.

## v1.3.2

- 60 fps video: with the switch on, the Samsung ProVisual cameras (id `20` rear, `90` front) are selected when CameraX lists them; otherwise the default camera is kept. HDR video is turned off while 60 fps is on, because the Samsung HAL refuses 4K at 60 together with 10-bit HDR.
- The vendor path now carries the frame rate (AE range 60 plus the Samsung tags, including `samsungSDK` and `enableMCTFwithReferenceFrame`) and skips CameraX's own 60 fps request, which the standard stream map caps at 30.
- A message after each 60 fps bind reports which camera id and how many Samsung tags were used.

## v1.3.1

- 60 fps now also tries the Samsung vendor path: the AE target range plus the `samsung.android.control.recordingMaxFps`/`recordingMinFps`/`recordingHint`/`samsungCamera` and `samsung.android.uniplugin.fps` tags, through Camera2 interop, because the Samsung HAL lists 4K only at 30 fps in the standard stream map. Only tags the camera lists in `availableCaptureRequestKeys` are used. If the session then fails, they are turned off for the rest of the process and the camera rebinds.

## v1.3.0

- 60 fps video on the rear and front camera (roadmap Phase 2). New "60 fps" switch in the quick settings panel, video mode only, off by default; shown when the camera reports a frame rate range reaching 60. With EIS available it is requested as `GroupableFeature.FPS_60` in the feature group (priority: quality, 60 fps, HDR, stabilization); otherwise through `VideoCapture.Builder.setTargetFrameRate(60..60)`. If CameraX has to drop it, a notice says so.

## v1.2.1

- HDR video is now recorded as limited-range HLG, like the Samsung camera does. CameraX asked the encoder for full-range HLG, which players showed washed out. The encoder data space is changed through CameraX's internal encoder factory (reflection plus an R8 keep rule); if that ever fails the recording stays full-range HDR.

## v1.2.0

- HDR video (roadmap Phase 2). New "HDR video" switch in the quick settings panel, video mode only, off by default. Shown only when the camera reports `HLG_10_BIT`. Records 10-bit HLG; with EIS on it is requested as `GroupableFeature.HDR_HLG10` in the feature group, otherwise through the preview and video dynamic range setters.
- If CameraX has to drop HDR to satisfy the other settings, a notice says the recording is SDR.
- In-video snapshots are re-probed per HDR state.

## v1.1.2

- Fix: Ultra HDR never took effect while "Remove EXIF after capture" was on, which is its default. Ultra HDR now works with it; EXIF is removed from the HDR file too. If that removal ever drops the gain map, the photo is saved as plain JPEG rather than keeping the EXIF.

## v1.1.1

- Fix: the Ultra HDR switch never appeared because its visibility was decided at startup, before the camera provider was ready. It is now checked each time the settings panel opens.

## v1.1.0

- Ultra HDR photos (roadmap Phase 1). New "Ultra HDR" switch in the quick settings panel, photo mode only, off by default. The switch is shown only when the camera reports `OUTPUT_FORMAT_JPEG_ULTRA_HDR`; if it never appears, the S25 Ultra's HAL does not expose Ultra HDR to third-party apps.
- Ultra HDR captures are saved as the camera produced them. If rewriting the EXIF would drop the gain map, the original bytes are kept. A capture that needs a crop is saved uncropped. "Remove EXIF after capture" keeps plain JPEG.

## v1.0.0

First Vcam release, based on GrapheneOS Camera 95.

- Rebrand: app name "Vcam", `applicationId` `com.vcam.app` (debug build `com.vcam.app.debug`).
- Releases are signed with the Vcam signing key and published by the `Release` workflow on `v*` tags.
- Project docs: `CLAUDE.md`, `AGENTS.md`, `MEMORY.md`, `ROADMAP.md`, `CHANGELOG.md`.
