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

## Tur 2 — Geri besleme döngüsü (bekliyor)

Değişiklik algılama (64x36 gri tonlamalı önizleme), `OverlayManager.setVisible`,
durum makinesi (IDLE/HIDING/CAPTURING/PROCESSING) ve `shownTranslations` güvenlik ağı.

## Tur 3 — Performans (bekliyor)

`PERF` loglarına göre karar:

- OCR > 400-500ms ise → yarı çözünürlük Rect çarpanı uygulanacak.
- Değilse → atlanacak ve gerekçe yazılacak.
