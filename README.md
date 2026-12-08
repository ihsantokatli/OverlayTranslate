# OverlayTranslate

Ekrandaki yabancı metni **cihaz içinde** tanıyıp (OCR) çeviren ve çeviriyi
orijinal metnin üzerine şeffaf kutularla çizen Android uygulaması.

Uygulama; ekran görüntüsünü MediaProjection ile alır, Google ML Kit ile metni
tanır, ML Kit On-Device Translation ile çevirir ve sonucu diğer uygulamaların
üzerinde gösterir. Çeviri için harici bir sunucuya metin gönderilmez.

> Durum: geliştirme aşamasında (`versionName 1.0`, `minSdk 26`).

---

## Özellikler

- **Ekran üzerinde çeviri:** Tanınan her metin bloğunun konumuna yerleşen
  yarı saydam çeviri kutuları.
- **Yüzen kontrol baloncuğu:** Ekran kenarına yapışan, sürüklenebilen ve
  açılır-kapanan baloncuk.
  - **Durdur / Devam Et:** Çeviriyi duraklatır, ekrandaki yazıları kaldırır;
    devam ettiğinde yeniden algılar ve çizer.
  - **Ayarlar:** Uygulamanın Ayarlar sekmesine doğrudan gider.
  - **Kapat:** Yakalamayı ve baloncuğu tamamen kapatır.
- **Üç sekme:** Çeviri, Geçmiş, Ayarlar.
- **Kalıcı tercihler:** Kaynak/hedef dil, baloncuk konumu ve overlay görünümü
  uygulama kapatılsa da korunur.
- **Çeviri geçmişi:** Tekrarlar ayıklanarak yerel olarak saklanır.
- **Görünüm ayarları:** Yazı ölçeği, arka plan saydamlığı ve arka plan rengi.
  Değişiklikler, çeviri durdurulup yeniden başlatıldığında uygulanır.
- **Kaydırmaya dayanıklı yakalama:** Ekran kayarken OCR çalıştırılmaz; kareler
  oturduktan sonra çeviri yapılır. Çeviri sürerken ekran değişirse eski sonuç
  çizilmez, güncel kare yeniden işlenir.

---

## Desteklenen diller

| Dil | Kaynak (OCR) | Hedef (çeviri) |
|-----|:---:|:---:|
| İngilizce | ✅ | ✅ |
| Türkçe | ✅ | ✅ |
| İspanyolca | ✅ | ✅ |
| Korece | ✅ | ✅ |
| Japonca | ✅ | ✅ |

Kaynak dil için Latin, Kore (Hangul) ve Japon (Kanji/Hiragana/Katakana)
OCR modelleri kullanılır. Çeviri modelleri Ayarlar ekranından indirilebilir,
indirme durumu ve yüzdesi gösterilir, indirilen modeller silinebilir.

---

## Gereksinimler

- Android 8.0 (API 26) veya üzeri
- Google Play Hizmetleri (ML Kit için)
- **Ekran yakalama izni** (her oturumda sorulur)
- **Diğer uygulamaların üzerinde gösterim** izni (`SYSTEM_ALERT_WINDOW`)
- Android 13+ için **bildirim izni**
- İlk kullanımda çeviri modelinin indirilmesi için internet bağlantısı
  (modeller indirildikten sonra çeviri çevrimdışı çalışır)

> Android 14+ sürümlerinde ekran yakalama token'ı yalnızca bir kez
> kullanılabildiği için uygulama, duraklatma sırasında MediaProjection
> oturumunu canlı tutar. Sistem oturumu sonlandırırsa yakalamayı yeniden
> başlatmak gerekir.

---

## Kurulum ve derleme

Projeyi Android Studio ile açın veya Gradle wrapper'ı kullanın:

```bash
# Hata ayıklama APK'sı
./gradlew assembleDebug

# Birim testleri
./gradlew testDebugUnitTest
```

APK çıktısı:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Windows'ta `gradlew.bat assembleDebug` kullanılabilir.

---

## Kullanım

1. Uygulamayı açın ve kaynak/hedef dili seçin.
2. **Çeviriyi Başlat** düğmesine basın.
3. Ekran yakalama iznini verin; overlay izni yoksa uygulama sizi ilgili
   ayar ekranına yönlendirir.
4. Çevrilmesini istediğiniz metni içeren uygulamaya geçin. Metinlerin üzerine
   çeviri kutuları çizilir.
5. Kenardaki baloncuktan çeviriyi duraklatabilir, devam ettirebilir,
   ayarlara gidebilir veya tamamen kapatabilirsiniz.

---

## Nasıl çalışır?

```text
MediaProjection
      │
      ▼
ImageReader ──► 64×36 gri önizleme ──► değişim algılama
      │                                      │
      │                              değişim yoksa bekle
      ▼                                      │
overlay gizlenir ──► kareler oturana kadar bekle
      │
      ▼
ML Kit OCR ──► ML Kit On-Device Translation ──► OverlayManager
      │
      ▼
orijinal metin kutularının üzerine çeviri çizilir
```

Temel teknik kararlar:

- **Bitmap'siz değişim algılama:** Statik ekranda her kare için Bitmap
  ayrılmaz; parlaklık düzlemi doğrudan 64×36 gri önizlemeye indirgenir.
- **Overlay maskeleme:** Uygulamanın kendi çizdiği kutular değişim hesabından
  çıkarılır; overlay'in görünmesi/kaybolması "içerik değişti" sayılmaz.
- **Oturma (settling) aşaması:** Kaydırma sırasında ardışık kareler
  karşılaştırılır; ekran durmadan OCR başlatılmaz.
- **Sonuç tazeliği:** OCR/çeviri sürerken en yeni kare tutulur. Sonuç
  hazır olduğunda metin kutuları değişmişse eski sonuç atılır; yeni kare
  işlenir. Böylece kaydırma sonrası yazıların karışması önlenir.
- **Çeviri önbelleği ve tekilleştirme:** Aynı metin tekrar çevrilmez;
  eşzamanlı aynı istekler tek ML Kit çağrısında birleştirilir.
- **Uyarlanabilir kare aralığı:** Hareket sırasında sık (120 ms), sabit
  ekranda seyrek (400 ms) örnekleme yapılır.

---

## Proje yapısı

```text
app/src/main/java/com/ihsantokatli/overlaytranslate/
├── MainActivity.kt                  # Giriş noktası, sekme yönlendirmesi
├── model/
│   ├── TextEntity.kt                # OCR metni + kutu + çeviri
│   └── TranslationHistoryItem.kt    # Geçmiş kaydı
├── ocr/
│   └── OcrManager.kt                # ML Kit OCR (Latin/Kore/Japon)
├── translation/
│   └── TranslationManager.kt        # ML Kit çeviri, LRU önbellek
├── overlay/
│   ├── OverlayManager.kt            # Çeviri kutularını çizen view
│   ├── OverlayStyle.kt              # Görünüm ayarları
│   ├── FloatingBubbleManager.kt     # Yüzen baloncuk + menü
│   └── BubbleGeometry.kt            # Saf konum/kenar hesapları
├── service/
│   └── ScreenCaptureService.kt      # Yakalama, OCR/çeviri hattı, durum
└── ui/theme/
    └── TranslatorDashboard.kt       # Çeviri / Geçmiş / Ayarlar sekmeleri
```

---

## Testler

Saf konum/kenar hesaplarını doğrulayan JVM birim testleri:

```bash
./gradlew testDebugUnitTest
```

`BubbleGeometryTest`; baloncuğun ekran sınırları içinde tutulması, kenara
yapışması ve yeniden boyutlandırma sonrası konumun korunmasını kapsar.

---

## Gizlilik

- Ekran görüntüleri yalnızca bellekte, çeviri için işlenir; diske kaydedilmez.
- OCR ve çeviri cihaz üzerinde çalışır; metinler çeviri için sunucuya
  gönderilmez.
- Çeviri geçmişi ve tercihler yalnızca uygulamanın yerel depolamasında tutulur.
- İlk model indirmesi Google Play Hizmetleri üzerinden yapılır.

---

## Bilinen sınırlar

- `FLAG_SECURE` ile korunan ekranlar (bazı bankacılık/DRM uygulamaları)
  yakalanamaz.
- Çok küçük veya düşük kontrastlı metinlerde OCR doğruluğu düşebilir.
- Uzun çeviri metinleri kutu sınırlarını aşabilir.
- Görünüm ayarları canlı uygulanmaz; durdur → devam et gerekir.
- Cihaz/emülatör olmadan yalnızca derleme ve birim testleri doğrulanmıştır;
  davranış testleri fiziksel cihazda yapılmalıdır.
