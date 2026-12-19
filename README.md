# StoryLoom (`com.storyloom.studio`)

قالب تطبيق أندرويد (يدعم **Android 7.0+ / minSdk 24**) لإدارة وتصيير أساليب التحريك المنفصلة عبر **GitHub Actions**.

## محتويات المستودع
- `styles_manifest.json` — سجل الأساليب المتوفرة وإصداراتها وبصمات SHA-256.
- `style_packs/karagoz-paper-puppets-v1.zip` — حزمة أسلوب **عرائس الكراكوز المورّق** منفصلة عن كود التطبيق.
- `scripts/unpack_styles.py` — سكريبت التحقق من SHA-256 وفك الضغط ووضع كل أسلوب داخل `app/src/main/assets/styles/<id>/`.
- `.github/workflows/unpack_styles.yml` — خط بناء GitHub Actions لفك ضغط الحزم والتحقق منها.
- `.github/workflows/build_android.yml` — خط بناء GitHub Actions لتجميع وبناء ملف الـ APK (Debug دائماً + Release معمّى بـ R8 عند توفر أسرار التوقيع).
- `app/` — مشروع Kotlin + Jetpack Compose + Media3 ExoPlayer (دعم Android 7.0+).

## خطوات التشغيل السريع على GitHub
1. ارفع محتويات هذا الملف المضغوط مباشرة إلى مستودع GitHub فارغ.
2. انتقل إلى تبويب **Actions** وشغّل **2. Build StoryLoom Android APK**.
3. حمّل ملف الـ APK من قسم **Artifacts**.

## إضافة أسلوب جديد مستقبلاً
1. ضع الملف المضغوط داخل `style_packs/`.
2. أضف بياناته ورقم إصداره وبصمة SHA-256 داخل `styles_manifest.json`.
3. ادفع التحديث لـ GitHub ليقوم خط البناء بفك الضغط والدمج تلقائياً.
