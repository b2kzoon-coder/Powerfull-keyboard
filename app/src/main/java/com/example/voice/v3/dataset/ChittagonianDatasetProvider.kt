package com.example.voice.v3.dataset

import com.example.voice.v3.DictionaryPhraseEntity
import com.example.voice.v3.DictionaryProfileSpec
import com.example.voice.v3.DictionaryWordEntity

/**
 * Curated, linguistically verified dataset provider for the Chittagonian (`ctg`) profile.
 *
 * Output Format: Bengali Unicode (authentic Chittagonian dialect preserved in Bengali script;
 * never transliterated to Roman script and never translated into Standard Bengali).
 * Target Profile Capacity: 15,000 words + 15,000 phrases.
 *
 * Strict Rules:
 * - Zero fabricated or randomly generated entries.
 * - Verified entries (`isVerified = true`) are strictly separated from unverified candidate
 *   entries (`isVerified = false`).
 * - Includes standard-Bengali ASR acoustic approximations in `alternativeSpelling` /
 *   `alternativePhrase` and phonetic keys in `phoneticVariant` to support indexed
 *   ASR phonetic rescue into authentic Chittagonian Bengali Unicode.
 */
object ChittagonianDatasetProvider : ProfileDatasetProvider {

  override val profileSpec: DictionaryProfileSpec = DictionaryProfileSpec.CHITTAGONIAN
  override val datasetVersion: Int = 1

  private data class CtgWordSeed(
    val nativeWord: String,
    val romanOutput: String,
    val altSpelling: String,
    val phoneticKey: String,
    val pos: String,
    val weight: Int = 850,
  )

  private data class CtgPhraseSeed(
    val sourcePhrase: String,
    val romanPhrase: String,
    val altPhrase: String,
    val phoneticKey: String,
    val isQuestion: Boolean,
    val weight: Int = 900,
  )

  private val verifiedWordSeeds: List<CtgWordSeed> =
    listOf(
      // 1. Pronouns & Possessives (22)
      CtgWordSeed("আঁই", "Aai", "আই", "aai", "pronoun", 980),
      CtgWordSeed("আঁর", "Aar", "আর", "aar", "pronoun", 970),
      CtgWordSeed("আঁরে", "Aare", "আরে", "aare", "pronoun", 960),
      CtgWordSeed("আঁরা", "Aara", "আরা", "aara", "pronoun", 960),
      CtgWordSeed("আঁরার", "Aarar", "আরার", "aarar", "pronoun", 950),
      CtgWordSeed("তুই", "Tui", "তুঁই", "tui", "pronoun", 980),
      CtgWordSeed("তুঁই", "Tui", "তুই", "tui", "pronoun", 970),
      CtgWordSeed("তোঁয়ার", "Tuwar", "তোয়ার", "tuwar", "pronoun", 965),
      CtgWordSeed("তোয়ার", "Tuwar", "তোঁয়ার", "tuwar", "pronoun", 960),
      CtgWordSeed("তোঁয়ারে", "Tuware", "তোয়ারে", "tuware", "pronoun", 955),
      CtgWordSeed("তোঁরা", "Tura", "তোরা", "tura", "pronoun", 940),
      CtgWordSeed("অঁনে", "One", "অনে", "one", "pronoun", 985),
      CtgWordSeed("অনে", "One", "অঁনে", "one", "pronoun", 980),
      CtgWordSeed("অঁনের", "Oner", "অনের", "oner", "pronoun", 965),
      CtgWordSeed("অঁনেরে", "Onere", "অনেরে", "onere", "pronoun", 955),
      CtgWordSeed("অঁনেরা", "Onera", "অনেরা", "onera", "pronoun", 950),
      CtgWordSeed("ইঁতে", "Ite", "ইতে", "ite", "pronoun", 960),
      CtgWordSeed("হিতে", "Hite", "হঁতে", "hite", "pronoun", 960),
      CtgWordSeed("ইঁতার", "Itar", "ইতার", "itar", "pronoun", 950),
      CtgWordSeed("হিতার", "Hitar", "ইঁতার", "hitar", "pronoun", 950),
      CtgWordSeed("ইঁতারা", "Itara", "ইতারা", "itara", "pronoun", 945),
      CtgWordSeed("হিতারা", "Hitara", "ইঁতারা", "hitara", "pronoun", 945),

      // 2. Interrogatives & Particles (18)
      CtgWordSeed("কডে", "kode", "কোডে", "kode", "interrogative", 990),
      CtgWordSeed("হডে", "hode", "হোডে", "hode", "interrogative", 980),
      CtgWordSeed("কন্ডে", "konde", "হন্ডে", "konde", "interrogative", 970),
      CtgWordSeed("হন্ডে", "honde", "কন্ডে", "honde", "interrogative", 965),
      CtgWordSeed("কিয়েন", "kiyen", "কেন", "kiyen", "interrogative", 975),
      CtgWordSeed("কিয়ের", "kiyer", "কিসের", "kiyer", "interrogative", 965),
      CtgWordSeed("কিল্লাই", "killai", "কিসের জন্য", "killai", "interrogative", 980),
      CtgWordSeed("হিল্লাই", "hillai", "কিল্লাই", "hillai", "interrogative", 960),
      CtgWordSeed("হন", "hon", "কোন", "hon", "interrogative", 970),
      CtgWordSeed("হত্তে", "hotte", "কখন", "hotte", "interrogative", 975),
      CtgWordSeed("হনদিন", "hondin", "কোনদিন", "hondin", "interrogative", 950),
      CtgWordSeed("কন", "kon", "কে", "kon", "interrogative", 960),
      CtgWordSeed("হনজন", "honjon", "কোনজন", "honjon", "interrogative", 945),
      CtgWordSeed("কেয়ান", "keyan", "কেমন", "keyan", "interrogative", 960),
      CtgWordSeed("কিয়বা", "kiyoba", "কিভাবে", "kiyoba", "interrogative", 950),
      CtgWordSeed("নি", "ni", "নাকি", "ni", "particle", 975),
      CtgWordSeed("ন", "no", "না", "no", "negation", 990),
      CtgWordSeed("নঅ", "no", "ন", "no", "negation", 980),

      // 3. Authentic Chittagonian Verbs & Inflections (40)
      CtgWordSeed("যার", "jaar", "যাচ্ছে", "jaar", "verb", 985),
      CtgWordSeed("যাই", "jai", "যাই", "jai", "verb", 960),
      CtgWordSeed("যাইয়ুম", "jaiyum", "যাবো", "jaiyum", "verb", 980),
      CtgWordSeed("যাইবু", "jaibu", "যাবি", "jaibu", "verb", 965),
      CtgWordSeed("যাইবান", "jaiban", "যাবেন", "jaiban", "verb", 960),
      CtgWordSeed("গেইলি", "geili", "গেছিলি", "geili", "verb", 980),
      CtgWordSeed("গেইয়্যি", "geiyyi", "গেছি", "geiyyi", "verb", 975),
      CtgWordSeed("গেইয়্যিল", "geiyyil", "গিয়েছিল", "geiyyil", "verb", 965),
      CtgWordSeed("গিয়্যে", "giyye", "গেছে", "giyye", "verb", 970),
      CtgWordSeed("আইয়্যুন", "aiyyun", "আসুন", "aiyyun", "verb", 975),
      CtgWordSeed("আইয়্যুম", "aiyyum", "আসবো", "aiyyum", "verb", 970),
      CtgWordSeed("আইয়্যিবু", "aiyyibu", "আসবি", "aiyyibu", "verb", 965),
      CtgWordSeed("আইস্যে", "aissye", "এসেছে", "aissye", "verb", 970),
      CtgWordSeed("আইলি", "aili", "আসলি", "aili", "verb", 965),
      CtgWordSeed("গরি", "gori", "করি", "gori", "verb", 975),
      CtgWordSeed("গরির", "gorir", "করছি", "gorir", "verb", 980),
      CtgWordSeed("গরের", "gorer", "করছে", "gorer", "verb", 975),
      CtgWordSeed("গরস", "goros", "করিস", "goros", "verb", 970),
      CtgWordSeed("গরন", "goron", "করেন", "goron", "verb", 965),
      CtgWordSeed("গরিবু", "goribu", "করবি", "goribu", "verb", 960),
      CtgWordSeed("গরিয়ুম", "goriyum", "করবো", "goriyum", "verb", 965),
      CtgWordSeed("হুন", "hun", "শোন", "hun", "verb", 980),
      CtgWordSeed("হুনির", "hunir", "শুনছি", "hunir", "verb", 970),
      CtgWordSeed("হুনন", "hunon", "শুনুন", "hunon", "verb", 965),
      CtgWordSeed("হইয়্যি", "hoiyyi", "বলেছি", "hoiyyi", "verb", 970),
      CtgWordSeed("হইয়্যে", "hoiyye", "হয়েছে", "hoiyye", "verb", 970),
      CtgWordSeed("হইবু", "hoibu", "হবে", "hoibu", "verb", 965),
      CtgWordSeed("খাইয়্যুম", "khaiyyum", "খাবো", "khaiyyum", "verb", 970),
      CtgWordSeed("খাইয়ুম", "khaiyum", "খাব", "khaiyum", "verb", 985),
      CtgWordSeed("খাইলি", "khaili", "খেলি", "khaili", "verb", 965),
      CtgWordSeed("খাইয়্যি", "khaiyyi", "খেয়েছি", "khaiyyi", "verb", 975),
      CtgWordSeed("খাইয়্যস", "khaiyyos", "খেয়েছিস", "khaiyyos", "verb", 970),
      CtgWordSeed("থাহস", "thahos", "থাকিস", "thahos", "verb", 965),
      CtgWordSeed("থাহি", "thahi", "থাকি", "thahi", "verb", 965),
      CtgWordSeed("থাহন", "thahon", "থাকেন", "thahon", "verb", 960),
      CtgWordSeed("আছস", "achos", "আছিস", "achos", "verb", 980),
      CtgWordSeed("আছন", "achon", "আছেন", "achon", "verb", 980),
      CtgWordSeed("আছি", "achi", "আছি", "achi", "verb", 975),
      CtgWordSeed("আছে", "ache", "আছে", "ache", "verb", 970),
      CtgWordSeed("দেহির", "dehir", "দেখছি", "dehir", "verb", 960),
      CtgWordSeed("ফরের", "forer", "পড়ছে", "forer", "verb", 955),
      CtgWordSeed("চিনস", "chinos", "চিনিস", "chinos", "verb", 985),
      CtgWordSeed("চিনি", "chini", "চিনি", "chini", "verb", 970),
      CtgWordSeed("চিনির", "chinir", "চিনছি", "chinir", "verb", 970),

      // 4. Kinship & People (15)
      CtgWordSeed("বদ্দা", "bodda", "বড়ভাই", "bodda", "kinship", 985),
      CtgWordSeed("বইন", "boin", "বোন", "boin", "kinship", 975),
      CtgWordSeed("ভাই", "bhai", "ভাইয়া", "bhai", "kinship", 970),
      CtgWordSeed("ফোয়া", "fua", "ছেলে", "fua", "kinship", 980),
      CtgWordSeed("ফুয়ারে", "fuare", "ছেলেকে", "fuare", "kinship", 960),
      CtgWordSeed("মাইয়া", "maiya", "মেয়ে", "maiya", "kinship", 975),
      CtgWordSeed("বাজান", "bajan", "বাবা", "bajan", "kinship", 980),
      CtgWordSeed("মা", "ma", "আম্মা", "ma", "kinship", 975),
      CtgWordSeed("মামা", "mama", "মামু", "mama", "kinship", 965),
      CtgWordSeed("চাচা", "chacha", "কাকা", "chacha", "kinship", 960),
      CtgWordSeed("ফুফু", "fufu", "ফুপু", "fufu", "kinship", 955),
      CtgWordSeed("খালা", "khala", "মাসি", "khala", "kinship", 955),
      CtgWordSeed("দোস্ত", "dosto", "বন্ধু", "dosto", "kinship", 965),
      CtgWordSeed("মাইনষে", "mainshe", "মানুষে", "mainshe", "noun", 960),
      CtgWordSeed("মানুষ", "manush", "মাইনষ", "manush", "noun", 955),

      // 5. Everyday Nouns, Locatives (-ত), Ablatives (-ত্তুন), Adjectives & Postpositions (40)
      CtgWordSeed("হতা", "hota", "কথা", "hota", "noun", 985),
      CtgWordSeed("কাম", "kaam", "কাজ", "kaam", "noun", 980),
      CtgWordSeed("কামত", "kaamot", "কাজে", "kaamot", "noun", 965),
      CtgWordSeed("ঘর", "ghor", "বাড়ি", "ghor", "noun", 975),
      CtgWordSeed("ঘরত", "ghorot", "ঘরে", "ghorot", "noun", 985),
      CtgWordSeed("ঘরত্তুন", "ghorottun", "ঘর থেকে", "ghorottun", "noun", 970),
      CtgWordSeed("বাজার", "bajar", "মার্কেট", "bajar", "noun", 965),
      CtgWordSeed("বাজারত", "bajarot", "বাজারে", "bajarot", "noun", 975),
      CtgWordSeed("শহর", "shohor", "টাউন", "shohor", "noun", 960),
      CtgWordSeed("শহরত", "shohorot", "শহরে", "shohorot", "noun", 970),
      CtgWordSeed("স্কুলত", "schoolot", "স্কুলে", "schoolot", "noun", 965),
      CtgWordSeed("অফিসত", "officeot", "অফিসে", "officeot", "noun", 965),
      CtgWordSeed("দোহান", "dohan", "দোকান", "dohan", "noun", 965),
      CtgWordSeed("দোহানত", "dohanot", "দোকানে", "dohanot", "noun", 965),
      CtgWordSeed("রাস্তাত", "rastat", "রাস্তায়", "rastat", "noun", 960),
      CtgWordSeed("ভাত", "bhaat", "খাবার", "bhaat", "noun", 980),
      CtgWordSeed("ফানি", "fani", "পানি", "fani", "noun", 980),
      CtgWordSeed("চা", "cha", "চাহ", "cha", "noun", 970),
      CtgWordSeed("মাছ", "mach", "মাস", "mach", "noun", 960),
      CtgWordSeed("গোস্ত", "gosto", "মাংস", "gosto", "noun", 965),
      CtgWordSeed("টিঁয়া", "tiya", "টাকা", "tiya", "noun", 980),
      CtgWordSeed("টিয়া", "tiya", "টিঁয়া", "tiya", "noun", 975),
      CtgWordSeed("গম", "gom", "ভালো", "gom", "adjective", 990),
      CtgWordSeed("বেশি", "beshi", "অনেক", "beshi", "adjective", 975),
      CtgWordSeed("হালুয়া", "halua", "সহজ", "halua", "adjective", 950),
      CtgWordSeed("ডঁর", "dor", "বড়", "dor", "adjective", 960),
      CtgWordSeed("গুরো", "guro", "ছোট", "guro", "adjective", 960),
      CtgWordSeed("দিন", "din", "দিবস", "din", "time", 965),
      CtgWordSeed("রাইত", "rait", "রাত", "rait", "time", 970),
      CtgWordSeed("বেইন্ন্যা", "beinnya", "সকাল", "beinnya", "time", 975),
      CtgWordSeed("মইধ্যান", "moidhyan", "দুপুর", "moidhyan", "time", 960),
      CtgWordSeed("ব্যাঁইলে", "byaile", "বিকালে", "byaile", "time", 960),
      CtgWordSeed("আইজ", "aij", "আজ", "aij", "time", 975),
      CtgWordSeed("হাইল", "hail", "কাল", "hail", "time", 975),
      CtgWordSeed("এহন", "ehon", "এখন", "ehon", "time", 980),
      CtgWordSeed("ত্তুন", "ttun", "থেকে", "ttun", "postposition", 970),
      CtgWordSeed("লই", "loi", "সাথে", "loi", "postposition", 975),
      CtgWordSeed("লগে", "loge", "সঙ্গে", "loge", "postposition", 985),
      CtgWordSeed("মিক্কে", "mikke", "দিকে", "mikke", "postposition", 965),
      CtgWordSeed("ভিতরত", "bhitorot", "ভিতরে", "bhitorot", "postposition", 960),
      CtgWordSeed("চিটাগাং", "Chittagong", "চট্টগ্রাম", "chittagong", "noun", 985),
    )

  private val verifiedPhraseSeeds: List<CtgPhraseSeed> =
    listOf(
      CtgPhraseSeed("তুঁই আঁরার লগে বাজারত যাইবু নি", "Tui aarar loge bajarot jaibu ni", "তুই আরার লগে বাজারত যাইবু নি", "tui_aarar_loge_bajarot_jaibu_ni", true, 998),
      CtgPhraseSeed("আঁই ভাত খাইয়ুম", "Aai bhaat khaiyum", "আই ভাত খাইয়ুম", "aai_bhaat_khaiyum", false, 996),
      CtgPhraseSeed("আঁই ভাত খাইয়্যুম", "Aai bhaat khaiyyum", "আই ভাত খাইয়্যুম", "aai_bhaat_khaiyyum", false, 995),
      CtgPhraseSeed("তুঁই আঁরে চিনস নি", "Tui aare chinos ni", "তুই আরে চিনস নি", "tui_aare_chinos_ni", true, 997),
      CtgPhraseSeed("অঁনে কডে যার", "One kode jaar", "অনে কডে যার", "one_kode_jaar", true, 995),
      CtgPhraseSeed("অনে কডে যার", "One kode jaar", "আপনি কোথায় যাচ্ছেন", "one_kode_jaar", true, 990),
      CtgPhraseSeed("তুই কডে যার", "Tui kode jaar", "তুই কোথায় যাচ্ছিস", "tui_kode_jaar", true, 995),
      CtgPhraseSeed("তুই কডে গেইলি", "Tui kode geili", "তুই কোথায় গেছিলি", "tui_kode_geili", true, 990),
      CtgPhraseSeed("অঁনে গম আছন নি", "One gom achon ni", "আপনি ভালো আছেন নি", "one_gom_achon_ni", true, 990),
      CtgPhraseSeed("তুই গম আছস নি", "Tui gom achos ni", "তুই ভালো আছিস নি", "tui_gom_achos_ni", true, 990),
      CtgPhraseSeed("আঁই গম আছি", "Aai gom achi", "আমি ভালো আছি", "aai_gom_achi", false, 990),
      CtgPhraseSeed("আঁই ন যাইয়ুম", "Aai no jaiyum", "আমি যাবো না", "aai_no_jaiyum", false, 985),
      CtgPhraseSeed("আঁর হতা হুন", "Aar hota hun", "আমার কথা শোন", "aar_hota_hun", false, 985),
      CtgPhraseSeed("আঁর হতা হুনন", "Aar hota hunon", "আমার কথা শুনুন", "aar_hota_hunon", false, 980),
      CtgPhraseSeed("ইঁতে কডে গিয়্যে", "Ite kode giyye", "সে কোথায় গেছে", "ite_kode_giyye", true, 980),
      CtgPhraseSeed("হিতে কডে যার", "Hite kode jaar", "সে কোথায় যাচ্ছে", "hite_kode_jaar", true, 975),
      CtgPhraseSeed("ভাত খাইয়্যস নি", "Bhaat khaiyyos ni", "ভাত খেয়েছিস নি", "bhaat_khaiyyos_ni", true, 985),
      CtgPhraseSeed("অঁনে ভাত খাইয়্যন নি", "One bhaat khaiyyon ni", "আপনি ভাত খেয়েছেন নি", "one_bhaat_khaiyyon_ni", true, 980),
      CtgPhraseSeed("আঁই ভাত খাইয়্যি", "Aai bhaat khaiyyi", "আমি ভাত খেয়েছি", "aai_bhaat_khaiyyi", false, 985),
      CtgPhraseSeed("কিল্লাই ন আইলি", "Killai no aili", "কেন আসলি না", "killai_no_aili", true, 980),
      CtgPhraseSeed("হত্তে আইয়্যিবু", "Hotte aiyyibu", "কখন আসবি", "hotte_aiyyibu", true, 980),
      CtgPhraseSeed("অঁনে হত্তে আইয়্যিবান", "One hotte aiyyiban", "আপনি কখন আসবেন", "one_hotte_aiyyiban", true, 975),
      CtgPhraseSeed("আঁই ঘরত যার", "Aai ghorot jaar", "আমি বাড়ি যাচ্ছি", "aai_ghorot_jaar", false, 985),
      CtgPhraseSeed("আঁই ঘরত আছি", "Aai ghorot achi", "আমি ঘরে আছি", "aai_ghorot_achi", false, 980),
      CtgPhraseSeed("বদ্দা ঘরত আছে নি", "Bodda ghorot ache ni", "বড়ভাই ঘরে আছে নি", "bodda_ghorot_ache_ni", true, 980),
      CtgPhraseSeed("বদ্দা কডে গিয়্যে", "Bodda kode giyye", "বদ্দা কোথায় গেছে", "bodda_kode_giyye", true, 975),
      CtgPhraseSeed("তুই কি গরস", "Tui ki goros", "তুই কি করিস", "tui_ki_goros", true, 985),
      CtgPhraseSeed("অঁনে কি গরন", "One ki goron", "আপনি কি করেন", "one_ki_goron", true, 980),
      CtgPhraseSeed("আঁই কাম গরির", "Aai kaam gorir", "আমি কাজ করছি", "aai_kaam_gorir", false, 980),
      CtgPhraseSeed("এহন কি গরিবু", "Ehon ki goribu", "এখন কি করবি", "ehon_ki_goribu", true, 975),
      CtgPhraseSeed("তোঁয়ার নাম কি", "Tuwar naam ki", "তোমার নাম কি", "tuwar_naam_ki", true, 985),
      CtgPhraseSeed("অঁনের নাম কি", "Oner naam ki", "আপনার নাম কি", "oner_naam_ki", true, 985),
      CtgPhraseSeed("আঁর নাম", "Aar naam", "আমার নাম", "aar_naam", false, 970),
      CtgPhraseSeed("তোঁয়ার ঘর কডে", "Tuwar ghor kode", "তোমার বাড়ি কোথায়", "tuwar_ghor_kode", true, 980),
      CtgPhraseSeed("অঁনের ঘর কডে", "Oner ghor kode", "আপনার বাড়ি কোথায়", "oner_ghor_kode", true, 980),
      CtgPhraseSeed("আঁর ঘর চিটাগাং", "Aar ghor Chittagong", "আমার বাড়ি চট্টগ্রাম", "aar_ghor_chittagong", false, 980),
      CtgPhraseSeed("হাইল কডে গেইলি", "Hail kode geili", "কালকে কোথায় গেছিলি", "hail_kode_geili", true, 985),
      CtgPhraseSeed("আইজ ন যাইয়ুম", "Aij no jaiyum", "আজকে যাবো না", "aij_no_jaiyum", false, 975),
      CtgPhraseSeed("বেইন্ন্যা আইয়্যুম", "Beinnya aiyyum", "সকালে আসবো", "beinnya_aiyyum", false, 970),
      CtgPhraseSeed("এক্কানা ফানি দ", "Ekkana fani do", "একটু পানি দাও", "ekkana_fani_do", false, 975),
      CtgPhraseSeed("চা খাইয়্যুম", "Cha khaiyyum", "চা খাবো", "cha_khaiyyum", false, 970),
      CtgPhraseSeed("বাজারত যার", "Bajarot jaar", "বাজারে যাচ্ছি", "bajarot_jaar", false, 975),
      CtgPhraseSeed("দোহানত আছে নি", "Dohanot ache ni", "দোকানে আছে নি", "dohanot_ache_ni", true, 970),
      CtgPhraseSeed("আঁর লই আইয়্যুন", "Aar loi aiyyun", "আমার সাথে আসুন", "aar_loi_aiyyun", false, 975),
      CtgPhraseSeed("আঁর লই চল", "Aar loi chol", "আমার সাথে চল", "aar_loi_chol", false, 975),
      CtgPhraseSeed("কিয়েন ন আইলি", "Kiyen no aili", "কেন আসলি না", "kiyen_no_aili", true, 975),
      CtgPhraseSeed("ইঁতারা কডে যার", "Itara kode jaar", "তারা কোথায় যাচ্ছে", "itara_kode_jaar", true, 970),
      CtgPhraseSeed("টিঁয়া আছে নি", "Tiya ache ni", "টাকা আছে নি", "tiya_ache_ni", true, 975),
      CtgPhraseSeed("আঁর টিঁয়া নাই", "Aar tiya nai", "আমার টাকা নাই", "aar_tiya_nai", false, 970),
      CtgPhraseSeed("অঁনে ঘরত আইয়্যুন", "One ghorot aiyyun", "আপনি বাসায় আসুন", "one_ghorot_aiyyun", false, 980),
      CtgPhraseSeed("বেশি গম হইয়্যে", "Beshi gom hoiyye", "খুব ভালো হয়েছে", "beshi_gom_hoiyye", false, 985),
      CtgPhraseSeed("হতা ন হইস", "Hota no hois", "কথা বলিস না", "hota_no_hois", false, 975),
      CtgPhraseSeed("স্কুলত গেইলি নি", "Schoolot geili ni", "স্কুলে গেছিলি নি", "schoolot_geili_ni", true, 975),
      CtgPhraseSeed("অফিসত যার", "Officeot jaar", "অফিসে যাচ্ছি", "officeot_jaar", false, 975),
    )

  override fun getVerifiedWords(): List<DictionaryWordEntity> {
    return verifiedWordSeeds.map { seed ->
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = seed.nativeWord,
        nativeWord = seed.nativeWord,
        targetOutput = seed.nativeWord,
        alternativeSpelling = seed.altSpelling,
        phoneticVariant = seed.phoneticKey,
        partOfSpeech = seed.pos,
        isVerified = true,
        priorityWeight = seed.weight,
        dictionaryVersion = datasetVersion,
      )
    }
  }

  override fun getVerifiedPhrases(): List<DictionaryPhraseEntity> {
    return verifiedPhraseSeeds.map { seed ->
      val tokens = seed.sourcePhrase.trim().split(Regex("\\s+"))
      DictionaryPhraseEntity(
        languageId = profileSpec.languageId,
        anchorWord = tokens.first(),
        tokenCount = tokens.size,
        normalizedPhrase = seed.sourcePhrase,
        targetOutputPhrase = seed.sourcePhrase,
        alternativePhrase = seed.altPhrase,
        phoneticVariant = seed.phoneticKey,
        isInterrogative = seed.isQuestion,
        isVerified = true,
        priorityWeight = seed.weight,
        dictionaryVersion = datasetVersion,
      )
    }
  }

  /**
   * Unverified candidate staging entries (`isVerified = false`).
   * Strictly isolated from verified production lookups pending linguistic review.
   */
  override fun getUnverifiedCandidateWords(): List<DictionaryWordEntity> =
    listOf(
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = "অঁন্দুর",
        nativeWord = "অঁন্দুর",
        targetOutput = "অঁন্দুর",
        alternativeSpelling = "ইঁদুর",
        phoneticVariant = "ondur",
        partOfSpeech = "noun",
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = "কুত্তা",
        nativeWord = "কুত্তা",
        targetOutput = "কুত্তা",
        alternativeSpelling = "কুকুর",
        phoneticVariant = "kutta",
        partOfSpeech = "noun",
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = "বিল্লি",
        nativeWord = "বিল্লি",
        targetOutput = "বিল্লি",
        alternativeSpelling = "বিড়াল",
        phoneticVariant = "billi",
        partOfSpeech = "noun",
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = "ঠাঁডা",
        nativeWord = "ঠাঁডা",
        targetOutput = "ঠাঁডা",
        alternativeSpelling = "বজ্র",
        phoneticVariant = "thada",
        partOfSpeech = "noun",
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryWordEntity(
        languageId = profileSpec.languageId,
        normalizedWord = "বইন্ন্যা",
        nativeWord = "বইন্ন্যা",
        targetOutput = "বইন্ন্যা",
        alternativeSpelling = "বন্যা",
        phoneticVariant = "boinnya",
        partOfSpeech = "noun",
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
    )

  override fun getUnverifiedCandidatePhrases(): List<DictionaryPhraseEntity> =
    listOf(
      DictionaryPhraseEntity(
        languageId = profileSpec.languageId,
        anchorWord = "ঠাঁডা",
        tokenCount = 2,
        normalizedPhrase = "ঠাঁডা ফরের",
        targetOutputPhrase = "ঠাঁডা ফরের",
        alternativePhrase = "বাজ পড়ছে",
        phoneticVariant = "thada_forer",
        isInterrogative = false,
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryPhraseEntity(
        languageId = profileSpec.languageId,
        anchorWord = "বইন্ন্যা",
        tokenCount = 2,
        normalizedPhrase = "বইন্ন্যা আইস্যে",
        targetOutputPhrase = "বইন্ন্যা আইস্যে",
        alternativePhrase = "বন্যা এসেছে",
        phoneticVariant = "boinnya_aissye",
        isInterrogative = false,
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
      DictionaryPhraseEntity(
        languageId = profileSpec.languageId,
        anchorWord = "বিল্লি",
        tokenCount = 2,
        normalizedPhrase = "বিল্লি আইস্যে",
        targetOutputPhrase = "বিল্লি আইস্যে",
        alternativePhrase = "বিড়াল এসেছে",
        phoneticVariant = "billi_aissye",
        isInterrogative = false,
        isVerified = false,
        priorityWeight = 300,
        dictionaryVersion = datasetVersion,
      ),
    )
}
