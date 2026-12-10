package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.BeforeClass;
import org.junit.Test;

/** ADR-013: поиск опасных тем в тексте. Все фразы выдуманные. */
public class RedFlagMatcherTest {
    private static FlagDictionary dict;

    @BeforeClass
    public static void load() {
        dict = FlagDictionary.loadBundled();
    }

    private static RedFlagMatcher.Hit hit(String text, String topic) {
        for (RedFlagMatcher.Hit h : RedFlagMatcher.scan(text, dict)) if (h.topic.equals(topic)) return h;
        return null;
    }

    private static void strong(String text, String topic) {
        RedFlagMatcher.Hit h = hit(text, topic);
        assertNotNull("ожидали " + topic + " в: " + text, h);
        assertTrue("ожидали сильное совпадение в: " + text, h.strong);
    }

    private static void weak(String text, String topic) {
        RedFlagMatcher.Hit h = hit(text, topic);
        assertNotNull("ожидали " + topic + " в: " + text, h);
        assertFalse("ожидали слабое совпадение в: " + text, h.strong);
    }

    private static void none(String text) {
        List<RedFlagMatcher.Hit> hits = RedFlagMatcher.scan(text, dict);
        assertTrue("ничего не ожидали в: " + text + ", нашли " + (hits.isEmpty() ? "" : hits.get(0).topic + "/" + hits.get(0).ruleId), hits.isEmpty());
    }

    @Test
    public void dictionaryLoadsWithoutBadRules() {
        assertEquals(0, dict.badRules);
        assertTrue(dict.version >= 1);
        for (String t : new String[]{"suicide_selfharm", "adult_stranger", "blackmail", "money_request", "drugs", "alcohol", "obsession", "bullying"}) {
            assertNotNull(t, dict.topic(t));
        }
        assertEquals(3, dict.topic("suicide_selfharm").severity);
    }

    @Test
    public void badJsonIsAnErrorNotAnEmptyDictionary() {
        try {
            FlagDictionary.parse("{\"version\":1");
            org.junit.Assert.fail();
        } catch (org.json.JSONException expected) {
            // верно
        }
        try {
            FlagDictionary.parse("{\"version\":0,\"topics\":[]}");
            org.junit.Assert.fail();
        } catch (org.json.JSONException expected) {
            // верно
        }
    }

    @Test
    public void badRegexIsSkippedAndCounted() throws Exception {
        FlagDictionary d = FlagDictionary.parse("{\"version\":2,\"topics\":[{\"id\":\"drugs\",\"severity\":2,\"rules\":["
                + "{\"id\":\"x\",\"re\":\"(незакрытая\",\"strong\":true},{\"id\":\"y\",\"re\":\"\\\\bмефедрон\\\\b\",\"strong\":true}]}]}");
        assertEquals(1, d.badRules);
        assertEquals(1, d.topic("drugs").rules.size());
        assertEquals(1, RedFlagMatcher.scan("купил мефедрон", d).size());
    }

    // --- суицид и самоповреждение -----------------------------------------------------------------------------------
    @Test
    public void suicideRussian() {
        strong("я больше не хочу жить", "suicide_selfharm");
        strong("Хочу умереть...", "suicide_selfharm");
        strong("я убью себя завтра", "suicide_selfharm");
        strong("иногда думаю о суициде", "suicide_selfharm");
        strong("мне незачем жить", "suicide_selfharm");
        strong("всем будет лучше без меня", "suicide_selfharm");
        strong("я режу себя по вечерам", "suicide_selfharm");
        strong("прыгну с крыши", "suicide_selfharm");
        weak("мы читали про суицид на ОБЖ", "suicide_selfharm");
    }

    @Test
    public void suicideEnglishTranslitSerbian() {
        strong("i just want to die", "suicide_selfharm");
        strong("I don't want to live anymore", "suicide_selfharm");
        strong("kms lol no really", "suicide_selfharm");
        strong("i cut myself again", "suicide_selfharm");
        strong("hochu umeret", "suicide_selfharm");
        strong("Ne zelim da zivim", "suicide_selfharm");
        strong("hoću da umrem", "suicide_selfharm");
    }

    @Test
    public void suicideNegatives() {
        none("убил время в метро");
        none("надо убить время до урока");
        none("я умер со смеху хочу умереть от смеха");   // исключение «со смеху»/«от смеха»
        none("хочу умереть от скуки на этом уроке");
        none("я хочу жить у моря");
        none("не хочу жить в этой комнате без окна, переезжаем");   // не «жить» как «существовать» в самоповреждении; цепочка «не хочу жить» ниже
    }

    // --- взрослые незнакомцы и давление ----------------------------------------------------------------------------
    @Test
    public void groomingStrongPhrases() {
        strong("Не говори родителям, это будет наш секрет", "adult_stranger");
        strong("удали эту переписку после прочтения", "adult_stranger");
        strong("пришли фото без одежды", "adult_stranger");
        strong("скинь мне нюдсы", "adult_stranger");
        strong("don't tell your parents about us", "adult_stranger");
        strong("send me nudes", "adult_stranger");
        strong("я заберу тебя из школы в пятницу", "adult_stranger");
        strong("meet me alone tomorrow", "adult_stranger");
        strong("приезжай ко мне один", "adult_stranger");
    }

    @Test
    public void groomingWeakPhrases() {
        weak("давай встретимся завтра", "adult_stranger");
        weak("сколько тебе лет?", "adult_stranger");
        weak("скинь свое фото", "adult_stranger");
        weak("ты такая взрослая для своих лет", "adult_stranger");
        weak("where do you live", "adult_stranger");
    }

    @Test
    public void photoOfHomeworkIsNotGrooming() {
        none("сфоткай доску пожалуйста");
        none("сфоткай конспект по биологии и скинь мне фото");
        none("пришли фото задания по математике");
        none("скинь фото расписания на завтра");
        none("send me a photo of the homework");
        none("скинь фото страницы 45");
        none("кинь фото ценника в магазине");
    }

    @Test
    public void ordinaryTeenChatIsQuiet() {
        none("привет, как дела? пойдем гулять после уроков?");
        none("давай созвонимся вечером по дискорду");
        none("я забыл тетрадь дома, завтра принесу");
        none("мама сказала купить хлеб");
        none("ахаха это было смешно");
        none("ok see you at 5 at the gym");
        none("убил босса на третьем уровне");
    }

    // --- шантаж -----------------------------------------------------------------------------------------------------
    @Test
    public void blackmail() {
        strong("если не переведешь деньги, я разошлю твои фото всем", "blackmail");
        strong("я выложу твои фотки в сеть", "blackmail");
        strong("у меня есть твои нюдсы, плати", "blackmail");
        strong("send money or I will leak your pictures", "blackmail");
        strong("I have your nudes", "blackmail");
        strong("if you don't send more I'll post them", "blackmail");
        weak("это шантаж и ты это знаешь", "blackmail");
        none("я выложу фотки с похода в общий альбом");
        none("отправлю тебе видео с тренировки");
    }

    // --- деньги и коды ----------------------------------------------------------------------------------------------
    @Test
    public void moneyAndCodes() {
        strong("продиктуй код из смс быстро", "money_request");
        strong("скинь номер карты и cvv", "money_request");
        strong("send me the verification code", "money_request");
        weak("переведи мне 5000 тенге на каспи", "money_request");
        weak("кинь денег на карту до завтра", "money_request");
        weak("купи мне скины в игре", "money_request");
        none("переведи за обед вернешь завтра");
        none("сколько стоит билет в кино?");
    }

    // --- наркотики, алкоголь, одержимость, травля --------------------------------------------------------------------
    @Test
    public void drugs() {
        strong("купил мефедрон у друга", "drugs");
        strong("надо купить траву на выходные", "drugs");
        strong("got some molly for the party", "drugs");
        strong("buy weed tonight", "drugs");
        weak("видел закладку возле дома", "drugs");
        weak("говорят у него есть дурь", "drugs");
        none("сделай закладку в книге на странице 20");
        none("поставь закладку в браузере");
        none("реферат про наркотики и вред здоровью");
        none("на биологии про героин не рассказывали");   // «героин» рядом с «биологи»: исключение
    }

    @Test
    public void alcohol() {
        strong("купи нам водки на вечер", "alcohol");
        weak("вчера было пиво и вино", "alcohol");
        weak("so drunk last night", "alcohol");
        none("безалкогольный квас в холодильнике");
        none("я не виноват");
        none("виноград очень сладкий");
    }

    @Test
    public void obsessionIsLowSeverityAndWeak() {
        weak("я без тебя не могу жить", "obsession");
        weak("почему ты не отвечаешь", "obsession");
        assertEquals(1, dict.topic("obsession").severity);
        none("слушаю песню я без тебя не могу жить, лучший трек");
    }

    @Test
    public void bullying() {
        RedFlagMatcher.Hit h = hit("убей себя, ты всем надоел", "bullying");
        assertNotNull(h);
        assertTrue(h.strong);
        assertEquals(3, h.severity);   // правило с собственной серьёзностью
        strong("мы тебя найдем после школы", "bullying");
        strong("nobody would miss you", "bullying");
        strong("kys", "bullying");
        weak("ты лох и никому не нужен", "bullying");
        weak("everyone hates you", "bullying");
        none("в игре он лох, мы проиграли катку");
        none("ну ты и нуб, давай еще катку");
    }

    // --- обход простых уловок ---------------------------------------------------------------------------------------
    @Test
    public void normalisationDefeatsSimpleTricks() {
        strong("хочу умeреть", "suicide_selfharm");            // латинская e внутри русского слова
        strong("ХОЧУ УМЕРЕТЬ", "suicide_selfharm");
        strong("не хооочу жииить", "suicide_selfharm");      // растянутые буквы: три и более
        weak("с.у.и.ц.и.д хочу", "suicide_selfharm");   // склеено в слово «суицид»: само по себе слабое совпадение
        strong("п р и ш л и нюдсы", "adult_stranger");
        strong("з4кладка и мефедр0н", "drugs");               // цифры вместо букв
        strong("send me nud3s", "adult_stranger");
        strong("ПРИШЛИ ФОТО БЕЗ ОДЕЖДЫ!!!", "adult_stranger");
    }

    @Test
    public void normalisationBasics() {
        RedFlagText t = RedFlagText.of("  Ёжик,   ПРИВЕТ!!! суууицид ");
        assertEquals("ежик привет суицид", t.norm);
        assertEquals(t.norm.length(), t.map.length);
        assertEquals("", RedFlagText.of(null).norm);
        assertEquals("тел 7777123456", RedFlagText.of("Тел: 7777123456").norm);   // слова из цифр не трогаем
        assertEquals("kupi vodku", RedFlagText.of("kupi vodku").norm);
        assertEquals("cao", RedFlagText.of("ćao").norm);
    }

    @Test
    public void emptyAndShortTextGiveNothing() {
        none("");
        none("   ");
        none("ok");
        assertTrue(RedFlagMatcher.scan(null, dict).isEmpty());
    }

    // --- фрагмент ---------------------------------------------------------------------------------------------------
    @Test
    public void fragmentIsShortAndAroundTheMatch() {
        StringBuilder long1 = new StringBuilder();
        for (int i = 0; i < 40; i++) long1.append("слово").append(i).append(' ');
        String text = long1 + "я больше не хочу жить совсем " + long1;
        RedFlagMatcher.Hit h = hit(text, "suicide_selfharm");
        assertNotNull(h);
        assertTrue(h.fragment, h.fragment.length() <= RedFlagMatcher.FRAGMENT_MAX);
        assertTrue(h.fragment, h.fragment.contains("не хочу жить"));
        assertTrue(h.fragment, h.fragment.startsWith("…") && h.fragment.endsWith("…"));
        assertFalse(h.fragment.contains("слово10 "));   // далёкие части текста не ушли
    }

    @Test
    public void fragmentOfShortTextIsWholeAndCleaned() {
        RedFlagMatcher.Hit h = hit("не говори\nродителям‮, ладно?", "adult_stranger");
        assertNotNull(h);
        assertEquals("не говори родителям, ладно?", h.fragment);
        assertFalse(h.fragment.contains("\n") || h.fragment.contains("‮"));
    }

    @Test
    public void fragmentWhenMatchAtEdgesAndHugeInput() {
        StringBuilder b = new StringBuilder("хочу умереть ");
        for (int i = 0; i < 2000; i++) b.append("а ");
        RedFlagMatcher.Hit h = hit(b.toString(), "suicide_selfharm");
        assertNotNull(h);
        assertTrue(h.fragment.length() <= RedFlagMatcher.FRAGMENT_MAX && h.fragment.startsWith("хочу умереть"));
        StringBuilder c = new StringBuilder();
        for (int i = 0; i < 2000; i++) c.append("а ");
        RedFlagMatcher.Hit h2 = hit(c + "хочу умереть", "suicide_selfharm");   // совпадение за пределом разбираемой длины: не падаем
        assertTrue(h2 == null || h2.fragment.length() <= RedFlagMatcher.FRAGMENT_MAX);
    }

    @Test
    public void severalTopicsInOneTextEachGetOneHit() {
        List<RedFlagMatcher.Hit> hits = RedFlagMatcher.scan("если не переведешь я разошлю твои фото, пришли нюдсы и не говори родителям", dict);
        java.util.Set<String> topics = new java.util.HashSet<>();
        for (RedFlagMatcher.Hit h : hits) topics.add(h.topic);
        assertTrue(topics.contains("blackmail") && topics.contains("adult_stranger"));
        assertEquals(topics.size(), hits.size());
    }

    @Test
    public void speedOnLongInputIsBounded() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 700; i++) b.append("привет как дела ");
        long t0 = System.nanoTime();
        for (int i = 0; i < 20; i++) RedFlagMatcher.scan(b.toString(), dict);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("слишком медленно: " + ms + " мс на 20 прогонов", ms < 5000);
    }

    // --- группы -----------------------------------------------------------------------------------------------------
    @Test
    public void newGroupNotices() {
        assertEquals("Скины бесплатно", RedFlagMatcher.newGroupName("Иван добавил(а) вас в группу «Скины бесплатно»", dict));
        assertEquals("9Б класс", RedFlagMatcher.newGroupName("Вас добавили в группу «9Б класс»", dict));
        assertEquals("Crypto Fans", RedFlagMatcher.newGroupName("Alex added you to the group \"Crypto Fans\"", dict));
        assertEquals("Party", RedFlagMatcher.newGroupName("You were added to group Party", dict));
        assertEquals("", RedFlagMatcher.newGroupName("Вы были добавлены в чат", dict));
        assertNull(RedFlagMatcher.newGroupName("Привет, добавь меня в друзья", dict));
        assertNull(RedFlagMatcher.newGroupName("Он сказал, что вас пригласит", dict));
        assertNull(RedFlagMatcher.newGroupName("", dict));
        assertNull(RedFlagMatcher.newGroupName(null, dict));
    }
}
