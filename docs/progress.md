# تقدّم مشروع خديجة

الشغل كله على branch `roadmap/phases`، ومفيش حاجة اتدمجت في `main`.

---

## مرحلة 0: خريطة المشروع

### الملفات المهمة

| الحاجة | مكانها |
|---|---|
| الواجهة كلها (الكلام، المزاج، الاختبارات، التمارين) | `app/src/main/assets/index.html` |
| الـ system prompt | `index.html` ← الدالة `defaultPrompt(p)`، وبتتبني من اسم المستخدم ونوعه. التعديل اليدوي بيتحفظ في `localStorage` تحت المفتاح `k.prompt2` |
| السياق اللي بيتضاف للـ prompt | `index.html` ← `context()`: آخر 5 أيام مزاج، وآخر اختبارين، وآخر 6 رسايل (كل رسالة متقصوصة لـ 250 حرف) |
| الجسر بين الواجهة والنموذج | `app/src/main/java/com/khadija/app/MainActivity.kt` ← `inner class Bridge` (`status`, `download`, `pick`, `load`, `send`, `stop`, `deleteModel`). الردود بترجع للصفحة كأحداث `window.khadijaEvent` |
| تحميل النموذج | `MainActivity.startDownload` بيستخدم `DownloadManager` ← `model.gguf.part`، وبعدين rename لـ `model.gguf` في `getExternalFilesDir`. أو `copyPicked` من ملف المستخدم |
| تشغيل النموذج | `MainActivity.loadModel` ← `engine.cleanUp()` لو فيه نموذج محمّل، وبعدين `loadModel(path)`، وبعدين `setSystemPrompt`. ولو نفس الـ persona ونفس المحادثة محمّلين قبل كده، بيتخطّى إعادة التحميل (`loadedKey`) |
| محرّك llama.cpp (JNI) | `lib/src/main/cpp/ai_chat.cpp`، ومأخوذ من مثال llama.cpp الرسمي للأندرويد |
| إعدادات التوليد | `ai_chat.cpp`: `temp=0.5`، `top_p=0.9`، `min_p=0.05` (الافتراضي)، `penalty_repeat=1.1` على آخر 64 توكن، `n_ctx=8192`، `n_batch=512`، threads من 2 لـ 4. وطول الرد الأقصى 700 توكن (`MainActivity.send`) |
| الـ chat template | `common_chat_templates_init(model, "")` بيقرا القالب من ملف GGUF، والتنسيق بيتم بـ `common_chat_format_single(..., use_jinja=false)`، يعني بالقوالب الثابتة في llama.cpp مش Jinja. Gemma مالهاش system role، فالـ system بيندمج مع أول رسالة user |
| منطق الأمان الحالي | مفيش كود أمان. كله تعليمات جوه الـ prompt، بالإضافة لتنبيه ثابت في اختبار PHQ-9 لو السؤال 9 إجابته أكبر من صفر |
| البناء | `.github/workflows/build.yml`: بينزّل llama.cpp على commit مثبّت (`b80ec40`)، ويبني `assembleRelease`، ويطلّع Release |
| التوقيع | من secrets اختيارية (`KHADIJA_KEYSTORE_B64` و`KHADIJA_KEY_PASSWORD`)، ولو مش موجودة بيستخدم مفتاح debug مؤقت |

### أهم 10 مشاكل محتملة (قبل أي تغيير)

1. **مفيش طبقة أمان ثابتة.** التعامل مع كلام الانتحار وإيذاء النفس معتمد كله على إن نموذج صغير (4B) يلتزم بالتعليمات، وده مش مضمون. المرحلة 1 بتحل ده.
2. **بيانات حساسة ممكن تطلع من الموبايل.** `android:allowBackup="true"`، فالمحادثات وتسجيلات المزاج (في `localStorage` جوه WebView) ممكن تتنسخ في backup جوجل. ده بيعارض وعد «كلامك جوه موبايلك بس». كمان البيانات مش متشفّرة.
3. **`@FastNative` على عمليات طويلة.** `load` و`processSystemPrompt` و`generateNextToken` عليهم `@FastNative`، وده مخصص للعمليات القصيرة جدًا، لأنه بيمنع الـ GC وهو شغال. تحميل نموذج 2.5 جيجا ممكن يعمل تقطيع أو ANR.
4. **تاريخ المحادثة جوه المحرّك ممكن يتلخبط.** رد خديجة بيتضاف لـ `chat_msgs` بس لما يخلص بتوكن النهاية (EOG). لو المستخدم داس «إيقاف» أو الرد وصل للحد الأقصى، الرد بيفضل في الـ KV cache ومش في التاريخ، فالقالب اللي بعده بيتبني غلط.
5. **حساب نقطة الوقف غلط.** `stop_generation_position = current_position + user_prompt_size + n_predict`، و`current_position` اتزوّد قبلها بـ `user_prompt_size`، فطول الرسالة بيتحسب مرتين.
6. **الـ chat template من غير Jinja.** القوالب الثابتة مش بتطابق قالب النموذج الحقيقي بالظبط، خصوصًا Gemma (مالهاش system) والإصدارات الجديدة من Qwen. ده ممكن يضعّف الالتزام بالتعليمات ويقلل الجودة.
7. **مفيش تأكيد لملف النموذج.** مفيش checksum، والشرط الوحيد إن حجم الملف أكبر من 100 ميجا. ملف ناقص أو غلط بيدّي رسالة فشل مبهمة. ورابط Gemma لسه ما اتجربش.
8. **الذاكرة.** سياق 8192 توكن بيستهلك حوالي 1.2 جيجا KV cache فوق 2.5 جيجا للنموذج. ومفيش فحص للرامات قبل التحميل، فالموبايلات اللي فيها 6 جيجا أو أقل ممكن التطبيق يتقفل عليها فجأة.
9. **مفيش اختبارات خالص.** لا unit tests ولا evals، فأي تعديل في الـ prompt أو الإعدادات بيتقاس بالإحساس بس.
10. **التحديثات بتمسح البيانات.** طول ما مفيش مفتاح توقيع ثابت، كل نسخة جديدة محتاجة مسح القديمة. وفيه كمان تسريب محتمل لوسوم `<think>` (بنشيلها في الواجهة بس، ومستهلكة توكنز).

حاجات تانية أقل أولوية:
- ترجمة GAD-7 وPHQ-9 للعامية مش رسمية.
- الـ WebView بيفتح أي لينك جواه (مفيش لينكات دلوقتي، بس لازم نقفل ده).
- مفيش تحقق من إن الـ JS bridge بيتنادى من الصفحة المحلية بس.

**commit:** `docs: project map and top risks (phase 0)`
