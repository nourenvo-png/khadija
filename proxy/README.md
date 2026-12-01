# سيرفر خديجة الصغير (Cloudflare Worker)

السيرفر ده بيشيل مفتاح Gemini، عشان المفتاح ميبقاش جوه التطبيق. وبيعمل 3 حاجات:
- بيتأكد إن الطلب جاي من تطبيقك (كود `APP_TOKEN`).
- بيحدد عدد الرسايل لكل موبايل في اليوم (`DAILY_LIMIT`، الافتراضي 50).
- بيبعت الكلام لـ Gemini مع البحث في جوجل (Grounding with Google Search)، ويرجّع الرد والمصادر.

## الإعداد (مرة واحدة، من كمبيوتر عليه Node.js)
1. اعمل حساب مجاني على Cloudflare.
2. خد مفتاح Gemini من Google AI Studio.
3. من فولدر `proxy`:
   ```
   npx wrangler login
   npx wrangler kv namespace create RATE
   ```
   انسخ الـ `id` اللي هيظهر، وحطه مكان `PASTE_KV_NAMESPACE_ID_HERE` في `wrangler.toml`.
4. حط الأسرار (هيطلب منك تكتبها، ومش بتتحفظ في الكود):
   ```
   npx wrangler secret put GEMINI_API_KEY
   npx wrangler secret put APP_TOKEN
   ```
   `APP_TOKEN` اختار له كلمة طويلة عشوائية (30 حرف أو أكتر).
   ولو عاوز تنزّل الملاحظات اللي المستخدمين وافقوا يبعتوها (👎)، ضيف كمان (اختياري):
   ```
   npx wrangler secret put EXPORT_TOKEN
   ```
5. ارفعه:
   ```
   npx wrangler deploy
   ```
   هيديك رابط زي `https://khadija-proxy.<اسمك>.workers.dev`.
6. في التطبيق: الإعدادات ← الوضع الأونلاين، وحط الرابط والـ `APP_TOKEN`، ووافق على شاشة الخصوصية.

## الملاحظات (👎) اللي المستخدم وافق يبعتها
- التطبيق بيشيل الأسماء والأرقام والعناوين قبل الإرسال، وبيوري المستخدم الكلام بالظبط قبل ما يوافق.
- السيرفر بيحفظها 180 يوم، ومن غير رقم الجهاز. والحد 20 ملاحظة في اليوم لكل جهاز.
- التنزيل (لصاحب المشروع بس):
  ```
  curl -H "Authorization: Bearer <EXPORT_TOKEN>" https://khadija-proxy.<اسمك>.workers.dev/feedback/export > feedback.jsonl
  ```
  من غير `EXPORT_TOKEN` التنزيل مقفول.

## مهم
- **الخطة المجانية من Gemini:** جوجل ممكن تستخدم الكلام لتحسين منتجاتها. عشان كده هي للتجربة الشخصية بس، والتطبيق بيقول كده صراحةً قبل ما الأونلاين يشتغل.
- **اسم النموذج:** موجود في `GEMINI_MODEL` في `wrangler.toml`. لو جوجل وقفت النموذج ده، غيّر الاسم لنموذج متاح.
- **الاختبارات:** `node proxy/test.mjs`. بتشتغل من غير نت ومن غير مفاتيح.
