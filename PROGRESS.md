# İlerleme Raporu (yeniplan.md)

Bu dosya `yeniplan.md`deki tur uygulamalarının durumunu kaydeder.
Doğrulama kapsamı: sadece **derleme** (`./gradlew assembleDebug`).
Cihaz/emülatör olmadığı için çalışma zamanı davranışları kullanıcıda test edilecek.

## Tur 0 — Ölçüm (tamamlandı)

`ScreenCaptureService.processFrame` içine `PERF` logları eklendi:

- `Image->Bitmap dönüşüm süresi`
- `Kare: WxH, kareler arası bekleme`
- `OCR süresi, blok sayısı`
- `Çeviri süresi, toplam kare süresi`

Logcat filtresi: `PERF`.

## Tur 1 — Hatalar ve UX (tamamlandı)

| Madde | Değişiklik | Commit |
|-------|-----------|--------|
| 1.1 | Servis durumu `StateFlow` ile paylaşılıyor (`ScreenCaptureService.isRunning`). Sistem MediaProjection'ı durdurunca buton otomatik "Çeviriyi Başlat"a döner. | `05c33d1` |
| 1.2 | Kaynak == hedef dilde başlat butonu devre dışı + uyarı metni. | `452607a` |
| 1.3 | Servis çalışırken iki dil butonu `enabled = !isRunning`. | `946771d` |
| 1.4 | Dil seçimi `SharedPreferences` (`translator_prefs`) ile kalıcı. | `d7f89f4` |
| 1.5 | Durum mesajı `statusMessage: StateFlow<String?>` (model indirme, hata). Hata mesajları 5 sn'de bir gösterilir (spam koruması). | `0c01d76` |
| 1.6 | Çeviri metnine koyu gölge katmanı (`setShadowLayer`) — okunabilirlik. | `450e8da` |
| 1.7 | `StaticLayout` `setItems`'ta bir kez hesaplanıp cache'leniyor; `onDraw` sadece çiziyor. | `de92117` |

Notlar:

- `collectAsState()` kullanıldı (`collectAsStateWithLifecycle` değil); yeni bağımlılık eklenmedi.
- ViewModel/DI (Hilt) kullanılmadı; servis durumu companion'da tutuluyor (plan kapsamı gereği).

## Tur 2 — Geri besleme döngüsü (tamamlandı, commit `b06cf2d`)

- `OverlayManager.setVisible(visible)` eklendi (view'ı kaldırmadan `visibility` değiştirir).
- `ScreenCaptureService`'e durum makinesi: `IDLE → HIDING → CAPTURING → PROCESSING → IDLE`.
  - `IDLE`: her kare için 64x36 gri tonlamalı önizleme üretilir, bir öncekiyle kıyaslanır.
    Overlay kutuları (önizleme ölçeğine çevrilip) karşılaştırma dışı bırakılır; overlay
    kendisi "değişiklik" sayılmaz. fark < `CHANGE_THRESHOLD(8.0f)` ise kare atılır, OCR çalışmaz.
  - `HIDING`: değişiklik algılanınca overlay `INVISIBLE`, `HIDE_DELAY_MS (120ms)` bekleme.
    Bu sırada gelen kareler atılır (gizleme geç etkili).
  - `CAPTURING`: gizlemeden sonra gelen ilk temiz kare OCR'a verilir.
  - `PROCESSING`: OCR + çeviri; iş bitince overlay geri açılır, önizleme tabanı güncellenir.
- Statik ekranda VirtualDisplay kare üretmeyebilir → `CAPTURE_TIMEOUT_MS (1500ms)` sonrası
  overlay geri açılıp `IDLE`'e dönülür (sonsuz bekleme yok).
- `shownTranslations` artık **güvenlik ağı**; ana mekanizma temiz yakalama.
- `PERF` loguna "Değişim ortalaması" eklendi.

## Tur 3 — Performans (beklemede — ölçüm gerekli)

`yeniplan.md` madde 3.1 ve 3.2, kararları **`PERF` loglarına** bağlı:

- **3.1 Yarı çözünürlük OCR:** atlandı. Gerekçe: cihazda ölçülen kalıcı OCR süresi
  **~310ms (4 blok)**; ilk karedeki 1492ms model lazy-load'ıydı, sonraki kareler 310ms'ye
  oturdu. Bu değer planın uygulama eşiğinin (400-500ms) altında. Ayrıca Tur 2 sonrası OCR
  yalnızca değişim anında çalıştığı için ~300-400ms gecikme kabul edilebilir. Yarı
  çözünürlük küçük metinlerde doğruluk düşüreceği için bu hızda uygulanmadı.
- **3.2 `Dispatchers.IO`/`Default`:** atlandı. Gerekçe: ML Kit zaten kendi thread'inde
  asenkron çalışıyor; önizleme karşılaştırması 64x36 (2304 piksel). `Image->Bitmap`
  dönüşümü ana thread'de ~**41-72ms** sürüyor ama bu OverlayTranslate'in kendi süreci
  (hedef uygulamanın ana thread'ini etkilemiyor) ve ekran sabitken kare üretilmediği için
  sürekli değil. Belirgin tıkanma kanıtı olmadığı için dokunulmadı.

## Kullanıcı testi için notlar (kısmen cihazdan doğrulandı)

Cihazdan gelen `PERF` logları: OCR ~310ms (4 blok), ilk kare 1492ms (model lazy-load),
`Image->Bitmap` 41-72ms. Tur 3 maddeleri bu ölçümlere göre atlandı (yukarıya bak).

Hâlâ kullanıcıda test edilmesi gerekenler:

- Statik ekranda beklerken Logcat'te sürekli OCR çalışmamalı (sadece "Değişim ortalaması" logu).
- Sayfa kaydırınca eski çeviri kutuları kalmamalı; titreme sadece içerik değiştiğinde olur.
- Servis durdurulunca (sistem ya da buton) buton "Çeviriyi Başlat"a dönmeli.

## Tur 2-3 sonrası bilinen sınırlar

- Uzun çeviri metni StaticLayout kutusunu aşabilir (taşma) — ele alınmadı.
- JVM unit testi eklenmedi (saf fonksiyonlar için) — kapsam dışı bırakıldı.
