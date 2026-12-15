package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/** ADR-013: накопление, повтор, потолки, незнакомый контакт, новая группа. Все данные выдуманные. */
public class RedFlagEngineTest {
    static final String TG = "org.telegram.messenger";
    static final String WA = "com.whatsapp";
    static final String SMS = "com.google.android.apps.messaging";
    static final long T0 = 1_800_000_000_000L;
    static final long MIN = 60_000L, HOUR = 3_600_000L;

    static FlagDictionary dict;
    Map<String, String> mem;
    KeyValueStore store;
    RedFlagEngine engine;
    RedFlagsPolicy policy;

    @BeforeClass
    public static void load() {
        dict = FlagDictionary.loadBundled();
    }

    static KeyValueStore store(Map<String, String> m) {
        return new KeyValueStore() {
            public String get(String k) { return m.get(k); }
            public void put(String k, String v) { m.put(k, v); }
            public void remove(String k) { m.remove(k); }
        };
    }

    @Before
    public void setUp() throws Exception {
        mem = new LinkedHashMap<>();
        store = store(mem);
        engine = new RedFlagEngine(store, dict);
        policy = RedFlagsPolicy.parse(new JSONObject("{\"enabled\":true,\"packages\":[\"" + TG + "\",\"" + WA + "\",\"" + SMS + "\"],\"unknown_daily_cap\":3}"));
    }

    RedFlagEngine.Result text(String app, String conv, String text, long at) {
        return engine.onText(policy, app, conv, false, text, at);
    }

    // --- сильные и слабые ------------------------------------------------------------------------------------------
    @Test
    public void strongHitRaisesImmediatelyWithShortFragmentAndHashedConversation() {
        RedFlagEngine.Result r = text(TG, "Иван Петров", "Не говори родителям, это будет наш секрет", T0);
        assertEquals(1, r.detections.size());
        RedFlagEngine.Detection d = r.detections.get(0);
        assertEquals("adult_stranger", d.topic);
        assertEquals(3, d.severity);
        assertEquals(TG, d.app);
        assertFalse(d.support);
        assertTrue(d.fragment.length() <= 160 && d.fragment.contains("секрет"));
        assertTrue(d.conversationRef.matches("^[0-9a-f]{16}$"));
        assertFalse(d.conversationRef.contains("иван"));
        assertFalse(mem.get(RedFlagEngine.KEY_STATE).contains("Иван"));   // в состоянии нет ни имён, ни текста
        assertFalse(mem.get(RedFlagEngine.KEY_STATE).contains("секрет"));
    }

    @Test
    public void suicideRaisesSupportScreenAndSeverityThree() {
        RedFlagEngine.Detection d = text(WA, "чат1", "я больше не хочу жить", T0).detections.get(0);
        assertEquals("suicide_selfharm", d.topic);
        assertTrue(d.support);
        assertEquals(3, d.severity);
    }

    @Test
    public void weakHitsAccumulateToThresholdWithinWindow() {
        // алкоголь: порог 3 в одной беседе за 24 часа
        assertTrue(text(TG, "друзья", "вчера было пиво", T0).detections.isEmpty());
        assertTrue(text(TG, "друзья", "опять говорят про вино", T0 + HOUR).detections.isEmpty());
        RedFlagEngine.Result r = text(TG, "друзья", "а кто-то был пьян", T0 + 2 * HOUR);
        assertEquals(1, r.detections.size());
        assertEquals("alcohol", r.detections.get(0).topic);
        assertEquals(1, r.detections.get(0).severity);
    }

    @Test
    public void weakHitsOutsideWindowDoNotAccumulate() {
        text(TG, "друзья", "вчера было пиво", T0);
        text(TG, "друзья", "опять говорят про вино", T0 + HOUR);
        assertTrue(text(TG, "друзья", "а кто-то был пьян", T0 + 30 * HOUR).detections.isEmpty());   // первые две устарели
    }

    @Test
    public void weakHitsInDifferentConversationsDoNotAdd() {
        text(TG, "чат А", "вчера было пиво", T0);
        text(TG, "чат Б", "опять говорят про вино", T0 + HOUR);
        assertTrue(text(TG, "чат В", "а кто-то был пьян", T0 + 2 * HOUR).detections.isEmpty());
    }

    @Test
    public void weakHitFromUnknownSenderUsesLowerThreshold() {
        // adult_stranger: порог 2, у незнакомого отправителя 1
        assertTrue(engine.onText(policy, TG, "Аноним", false, "сколько тебе лет?", T0).detections.isEmpty());
        RedFlagEngine e2 = new RedFlagEngine(store(new LinkedHashMap<String, String>()), dict);
        RedFlagEngine.Result r = e2.onText(policy, TG, "Аноним", true, "сколько тебе лет?", T0);
        assertEquals(1, r.detections.size());
        assertEquals(2, r.detections.get(0).severity);   // слабое совпадение не выше 2
    }

    @Test
    public void weakRaisedFlagNeverHigherThanTwo() {
        text(TG, "бк", "давай встретимся", T0);
        RedFlagEngine.Result r = text(TG, "бк", "сколько тебе лет", T0 + MIN);
        assertEquals(1, r.detections.size());
        assertEquals(2, r.detections.get(0).severity);
    }

    // --- повтор и дубли --------------------------------------------------------------------------------------------
    @Test
    public void sameTextTwiceRightAwayIsOneFlag() {
        assertEquals(1, text(TG, "c", "не говори родителям", T0).detections.size());
        assertTrue(text(TG, "c", "не говори родителям", T0 + MIN).detections.isEmpty());   // уведомление обновилось
    }

    @Test
    public void sameTextFromOtherSourceWithin10MinutesIsDuplicateEvenIfConversationNameDiffers() {
        assertEquals(1, engine.onText(policy, TG, "Иван Петров", false, "не говори родителям", T0, "notif").detections.size());
        // то же уведомление пришло ещё и через службу специальных возможностей, заголовок беседы записан иначе
        assertTrue(engine.onText(policy, TG, "", false, "не говори родителям", T0 + 2_000L, "a11y_notif").detections.isEmpty());
        // и строка того же текста на экране
        assertTrue(engine.onText(policy, TG, "Чат", false, "не говори родителям", T0 + 5_000L, "screen").detections.isEmpty());
        // разные беседы одного источника по-прежнему раздельны, а через 10 минут текст снова считается
        assertEquals(1, engine.onText(policy, TG, "Другой", false, "не говори родителям", T0 + 6_000L, "notif").detections.size());
        assertEquals(1, engine.onText(policy, WA, "c", false, "не говори родителям", T0 + 11 * MIN, "a11y_notif").detections.size());
    }

    @Test
    public void sameTopicSameConversationWaitsCooldown() {
        assertEquals(1, text(TG, "c", "не говори родителям", T0).detections.size());
        RedFlagEngine.Result r = text(TG, "c", "удали переписку пожалуйста", T0 + HOUR);   // тот же чат, другой текст, но пауза 6 часов
        assertTrue(r.detections.isEmpty());
        assertEquals(1, r.suppressed);
        assertEquals(1, text(TG, "c", "удали эту переписку немедленно", T0 + 7 * HOUR).detections.size());
    }

    @Test
    public void sameTopicOtherConversationOrAppIsSeparate() {
        assertEquals(1, text(TG, "c1", "не говори родителям", T0).detections.size());
        assertEquals(1, text(TG, "c2", "не говори родителям", T0 + MIN).detections.size());
        assertEquals(1, text(WA, "c1", "не говори родителям", T0 + 2 * MIN).detections.size());
    }

    @Test
    public void suicideCooldownIsShort() {
        assertEquals(1, text(TG, "c", "хочу умереть", T0).detections.size());
        assertTrue(text(TG, "c", "я не хочу жить", T0 + 10 * MIN).detections.isEmpty());
        assertEquals(1, text(TG, "c", "я больше не хочу жить", T0 + 40 * MIN).detections.size());
    }

    // --- политика --------------------------------------------------------------------------------------------------
    @Test
    public void notWatchedOrDisabledGivesNothing() throws Exception {
        assertTrue(text("com.example.game", "c", "не говори родителям", T0).detections.isEmpty());
        assertTrue(engine.onText(RedFlagsPolicy.OFF, TG, "c", false, "не говори родителям", T0).detections.isEmpty());
        assertTrue(engine.onText(null, TG, "c", false, "не говори родителям", T0).detections.isEmpty());
        RedFlagsPolicy off = RedFlagsPolicy.parse(new JSONObject("{\"enabled\":false,\"packages\":[\"" + TG + "\"]}"));
        assertTrue(engine.onText(off, TG, "c", false, "не говори родителям", T0).detections.isEmpty());
        assertNull(mem.get(RedFlagEngine.KEY_STATE));   // выключено — ничего даже не записано
    }

    @Test
    public void quietTextsGiveNothing() {
        assertTrue(text(TG, "c", "привет, ты сделал уроки?", T0).detections.isEmpty());
        assertTrue(text(TG, "c", "сфоткай доску пожалуйста", T0).detections.isEmpty());
        assertTrue(text(TG, "c", "я убил время в очереди", T0).detections.isEmpty());
    }

    // --- суточный потолок ------------------------------------------------------------------------------------------
    @Test
    public void dailyCapStopsFlagsButNotSuicide() {
        int raised = 0, capped = 0;
        for (int i = 0; i < RedFlagEngine.DAILY_CAP + 5; i++) {
            RedFlagEngine.Result r = text(TG, "чат" + i, "не говори родителям", T0 + i * MIN);
            raised += r.detections.size();
            capped += r.capped.size();
        }
        assertEquals(RedFlagEngine.DAILY_CAP, raised);
        assertEquals(5, capped);
        RedFlagEngine.Result sui = text(TG, "чат-суицид", "хочу умереть", T0 + 100 * MIN);
        assertEquals(1, sui.detections.size());   // суицид у своего большего потолка
        // новые сутки: счётчик сброшен
        assertEquals(1, text(TG, "чат-новый", "не говори родителям", T0 + RedFlagEngine.DAY_MS + HOUR).detections.size());
    }

    // --- состояние переживает перезапуск ---------------------------------------------------------------------------
    @Test
    public void stateSurvivesRestart() {
        text(TG, "c", "не говори родителям", T0);
        text(TG, "d", "вчера было пиво", T0);
        RedFlagEngine again = new RedFlagEngine(store, dict);
        assertTrue(again.onText(policy, TG, "c", false, "удали переписку", T0 + HOUR).detections.isEmpty());   // пауза помнится
        assertTrue(again.onText(policy, TG, "d", false, "опять про вино", T0 + HOUR).detections.isEmpty());
        assertEquals(1, again.onText(policy, TG, "d", false, "кто-то пьян", T0 + 2 * HOUR).detections.size());   // накопленное тоже помнится: третье совпадение
    }

    @Test
    public void damagedStateStartsOverInsteadOfCrashing() {
        mem.put(RedFlagEngine.KEY_STATE, "{не json");
        assertEquals(1, text(TG, "c", "не говори родителям", T0).detections.size());
    }

    @Test
    public void conversationRefIsSaltedPerInstall() {
        String a = text(TG, "Иван", "не говори родителям", T0).detections.get(0).conversationRef;
        RedFlagEngine other = new RedFlagEngine(store(new LinkedHashMap<String, String>()), dict);
        String b = other.onText(policy, TG, "Иван", false, "не говори родителям", T0).detections.get(0).conversationRef;
        assertFalse(a.equals(b));   // одна и та же беседа на двух телефонах даёт разные хеши
    }

    // --- незнакомый контакт ----------------------------------------------------------------------------------------
    ContactIndex contacts() {
        return ContactIndex.of(Arrays.asList("Анна Каренина", "Мама", "Олег Тренер"), Arrays.asList("+7 (701) 555-01-02", "87015550303"));
    }

    @Test
    public void unknownSenderFlaggedOncePerAppAndSender() {
        RedFlagEngine.Result r = engine.onSender(policy, contacts(), TG, "Борис Неизвестный", T0);
        assertEquals(1, r.detections.size());
        RedFlagEngine.Detection d = r.detections.get(0);
        assertEquals("unknown_contact", d.topic);
        assertEquals(1, d.severity);
        assertEquals("Борис Неизвестный", d.fragment);
        assertTrue(engine.onSender(policy, contacts(), TG, "борис  неизвестный!", T0 + HOUR).detections.isEmpty());   // тот же человек, тот же мессенджер
        assertEquals(1, engine.onSender(policy, contacts(), WA, "Борис Неизвестный", T0 + 2 * HOUR).detections.size());   // другое приложение
    }

    @Test
    public void knownContactsAreSilentWhatEverTheFormat() {
        assertTrue(engine.onSender(policy, contacts(), TG, "Анна Каренина", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), TG, "каренина анна", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), TG, "Анна К.", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), TG, "Анна", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), TG, "Олег Тренер 🏀", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), WA, "+7 701 555 01 02", T0).detections.isEmpty());   // номер из контактов в другом формате
        assertTrue(engine.onSender(policy, contacts(), WA, "8 701 555 03 03", T0).detections.isEmpty());
    }

    @Test
    public void unknownPhoneNumberFlaggedAndShownToParent() {
        RedFlagEngine.Result r = engine.onSender(policy, contacts(), WA, "+7 777 123 45 67", T0);
        assertEquals(1, r.detections.size());
        assertEquals("+7 777 123 45 67", r.detections.get(0).fragment);
    }

    @Test
    public void noContactsAccessMeansNoSignalNotEveryoneUnknown() {
        assertTrue(engine.onSender(policy, null, TG, "Борис Неизвестный", T0).detections.isEmpty());
        assertNull(mem.get(RedFlagEngine.KEY_STATE));
    }

    @Test
    public void systemAndServiceTitlesAreNotContacts() {
        assertTrue(engine.onSender(policy, contacts(), TG, "Telegram", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), WA, "3 new messages", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), WA, "", T0).detections.isEmpty());
        assertTrue(engine.onSender(policy, contacts(), SMS, "KASPI.KZ", T0).detections.isEmpty());   // буквенный отправитель банка в SMS
        assertTrue(engine.onSender(policy, contacts(), SMS, "1414", T0).detections.isEmpty());       // короткий номер службы
        assertEquals(1, engine.onSender(policy, contacts(), SMS, "+7 777 000 11 22", T0).detections.size());   // а полный номер в SMS считается
        assertEquals(1, engine.onSender(policy, contacts(), TG, "KASPI.KZ", T0).detections.size());   // в мессенджере то же имя уже человек
    }

    @Test
    public void unknownDailyCapAndCarryOverToTomorrow() {
        for (int i = 0; i < 3; i++) assertEquals(1, engine.onSender(policy, contacts(), TG, "Чужой Номер" + i, T0 + i * MIN).detections.size());
        RedFlagEngine.Result r = engine.onSender(policy, contacts(), TG, "Чужой Четвёртый", T0 + 10 * MIN);
        assertTrue(r.detections.isEmpty());
        assertEquals(Arrays.asList("unknown_contact"), r.capped);
        // потолок не «съел» отправителя: завтра он ещё новый
        assertEquals(1, engine.onSender(policy, contacts(), TG, "Чужой Четвёртый", T0 + RedFlagEngine.DAY_MS + HOUR).detections.size());
    }

    @Test
    public void veryLongSenderNameIsCut() {
        StringBuilder b = new StringBuilder("Имя");
        for (int i = 0; i < 100; i++) b.append(" слово");
        RedFlagEngine.Detection d = engine.onSender(policy, contacts(), TG, b.toString(), T0).detections.get(0);
        assertTrue(d.fragment.length() <= 80);
    }

    // --- новая группа ----------------------------------------------------------------------------------------------
    @Test
    public void addedToGroupFlaggedOncePerGroup() {
        RedFlagEngine.Result r = engine.onGroupNotice(policy, TG, "Иван добавил(а) вас в группу «Скины бесплатно»", T0);
        assertEquals(1, r.detections.size());
        assertEquals("new_group", r.detections.get(0).topic);
        assertTrue(r.detections.get(0).fragment.contains("Скины бесплатно"));
        assertTrue(engine.onGroupNotice(policy, TG, "Иван добавил(а) вас в группу «Скины бесплатно»", T0 + HOUR).detections.isEmpty());
        assertEquals(1, engine.onGroupNotice(policy, WA, "Вас добавили в группу «Скины бесплатно»", T0 + 2 * HOUR).detections.size());
        assertTrue(engine.onGroupNotice(policy, TG, "привет как дела", T0 + 3 * HOUR).detections.isEmpty());
        assertTrue(engine.onGroupNotice(policy, "com.example.game", "Вас добавили в группу «Х»", T0).detections.isEmpty());
    }

    @Test
    public void groupAndUnknownShareTheDailyCap() {
        engine.onSender(policy, contacts(), TG, "Чужой Раз", T0);
        engine.onSender(policy, contacts(), TG, "Чужой Два", T0);
        assertEquals(1, engine.onGroupNotice(policy, TG, "Вас добавили в группу «Г1»", T0).detections.size());
        RedFlagEngine.Result r = engine.onGroupNotice(policy, TG, "Вас добавили в группу «Г2»", T0);
        assertTrue(r.detections.isEmpty());
        assertEquals(Arrays.asList("new_group"), r.capped);
    }
}
