package org.ry007.agent;

/**
 * Тексты экрана (русский). Строки в Java, а не в res/values: экраны строятся кодом, и логику можно собирать и проверять
 * без Android SDK. Перевод на другие языки вынесем в ресурсы, когда они понадобятся.
 */
public final class T {
    private T() {}

    public static final int TERMS_VERSION = 3;   // 2: цель дня и проверка активности (ADR-019); 3: общий лимит на развлечения (ADR-023)

    public static final String APP_NAME = "RY007";
    public static final String TERMS_TITLE = "Условия пользования телефоном";
    public static final String TERMS_BODY =
            "Этот телефон подключён к родительскому контролю RY007. Прочитайте, что это значит.\n\n"
            + "Телефон остаётся обычным: по умолчанию ничего не запрещено. Ограничение появляется, только когда есть конкретный "
            + "риск, и у него всегда есть срок. Когда срок кончается, мера снимается сама.\n\n"
            + "Что видит родитель:\n"
            + "• какие приложения вы открываете и сколько времени;\n"
            + "• какие приложения установлены новые;\n"
            + "• где находится телефон: по просьбе родителя и по правилам семьи;\n"
            + "• состояние телефона: заряд, связь, когда он был на связи;\n"
            + "• попытки обойти контроль: выключить агента, сбросить телефон, включить режим разработчика, сменить время.\n\n"
            + "Опасные темы в переписке. Телефон сам распознаёт опасные темы: самоповреждение и суицид, наркотики, алкоголь, "
            + "одержимость, травлю, шантаж и угрозы, просьбы о деньгах и кодах, давление взрослых незнакомцев (просьбы о фото, "
            + "встрече, секрете). Для этого телефон читает на самом телефоне текст входящих уведомлений и текст на экране в "
            + "мессенджерах из списка (например Telegram, WhatsApp, ВКонтакте, Instagram, Viber, SMS); пароли он не читает. "
            + "Если тема найдена, родителю уходит только тема, серьёзность, приложение, время и короткий фрагмент текста "
            + "(до 160 знаков вокруг найденного). Вся переписка остаётся на телефоне. Родитель переписку не читает.\n\n"
            + "Новые знакомые. Телефон замечает, если вам пишет человек, которого нет в контактах телефона, или если вас добавили "
            + "в новую группу или чат. Родителю уходит имя этого человека или группы и название приложения: один раз для нового "
            + "человека или группы. Это сигнал внимания, а не обвинение.\n\n"
            + "Меры. Бывают предупреждение, пауза перед запуском приложения, замедление приложения и блокировка. "
            + "Когда мера срабатывает, вы видите её причину, если родитель не выключил показ причин. "
            + "Любое решение можно оспорить: кнопка «Оспорить» отправляет ваше возражение родителю.\n\n"
            + "Цель дня. Родитель может поставить цель на день, например «занятие в приложении не меньше 30 минут». Пока цель не "
            + "выполнена, при запуске других приложений появляется окно с напоминанием, а после первого раза нужно собрать пазл. "
            + "Когда идёт цель дня, телефон проверяет, что ты действительно занимаешься: смотрит на нажатия и изменения экрана в "
            + "приложении цели. Снимки экрана не сохраняются и никуда не отправляются, родитель видит только минуты.\n\n"
            + "Лимит на развлечения. Родитель может задать общее время в день на игры, видео, соцсети и мессенджеры. Когда оно "
            + "кончается, вместо такого приложения открывается учебное (по умолчанию Duolingo), и удалить его, пока действует лимит, "
            + "нельзя. Если его нет на телефоне, агент откроет Google Play и сам нажмёт «Установить».\n\n"
            + "Агент нельзя удалить или отключить: он управляет устройством. Экстренный вызов работает всегда.";
    public static final String AGREE = "Согласен";
    public static final String DISAGREE = "Не согласен";
    public static final String DISAGREE_NOTE = "Без согласия телефон привязать нельзя. Поговорите с родителем.";

    public static final String ENROLL_TITLE = "Привязка к родителю";
    public static final String ENROLL_HINT = "Введите код, который родитель получил в приложении: пример ABCDE-23456.";
    public static final String SERVER_HINT = "Адрес сервера (https://...)";
    public static final String CODE_HINT = "Код привязки";
    public static final String ENROLL_BUTTON = "Привязать";
    public static final String ENROLLING = "Привязываю...";

    public static final String STATUS_TITLE = "Агент RY007";
    public static final String OPEN_BY_DEFAULT = "Телефон открыт. Ограничения включаются только на срок и с причиной.";
    public static final String NO_MEASURES = "Сейчас нет действующих мер.";
    public static final String MEASURES_TITLE = "Действующие меры";
    public static final String SYNC_NOW = "Обновить сейчас";
    public static final String APPEAL = "Оспорить";
    public static final String APPEAL_SENT = "Возражение отправлено родителю.";
    public static final String APPEAL_WAIT = "Возражение уже отправлено. Подождите ответа родителя.";
    public static final String EMERGENCY = "Экстренный вызов";

    // Код доступа к приложению (ADR-012)
    public static final String CODE_TITLE = "Введите код доступа";
    public static final String CODE_HINT_ENTER = "Код (4-8 цифр)";
    public static final String CODE_WHY = "Введите код";
    public static final String CODE_OPEN = "Открыть";
    public static final String CODE_CANCEL = "Отмена";
    public static final String CODE_WRONG = "Код неверный.";
    public static final String CODE_BAD_FORMAT = "Код состоит из 4-8 цифр.";
    public static final String CODE_NO_CHECK = "Не удалось проверить код. Попробуйте ещё раз.";
    public static String codeTriesLeft(int n) { return "Код неверный. Осталось попыток до паузы: " + n + "."; }
    public static String codeWait(long seconds) {
        return seconds >= 60 ? "Слишком много неверных вводов. Подождите " + ((seconds + 59) / 60) + " мин."
                : "Слишком много неверных вводов. Подождите " + seconds + " с.";
    }

    // Общий лимит на развлечения (ADR-023); показываются только при включённом показе причин
    public static String limitRedirect(String reason) {
        return "Время на развлечения на сегодня вышло." + (reason != null ? " " + reason(reason) : "");
    }
    public static String limitWarning(String reason) {
        return "Осталась минута развлечений на сегодня." + (reason != null ? " " + reason(reason) : "");
    }
    public static String limitLine(int usedMinutes, int limitMinutes) {
        return "Развлечения: " + (usedMinutes < 0 ? "неизвестно" : String.valueOf(usedMinutes)) + " из " + limitMinutes + " мин";
    }

    public static final String BLOCKED_TITLE = "Телефон заблокирован родителем";
    public static final String BLOCKED_NO_REASON = "Родитель включил блокировку телефона.";
    public static final String SUSPENDED_TITLE = "Приложение приостановлено";
    public static final String GATE_WARN_TITLE = "Это приложение под присмотром";
    public static final String GATE_PAUSE_TITLE = "Подумайте, точно ли открыть";
    public static final String GATE_NO_REASON = "Родитель включил для этого приложения предупреждение.";
    public static final String GATE_OPEN = "Всё равно открыть";
    public static final String GATE_CANCEL = "Не открывать";
    public static String gateWait(int seconds) { return "Подождите " + seconds + " с"; }

    public static String reason(String reason) { return "Причина: " + reason; }
    public static String until(String when) { return "Действует до " + when; }

    public static final String SETUP_TITLE = "Нужно включить";
    public static final String SETUP_USAGE = "Доступ к статистике использования";
    public static final String SETUP_USAGE_WHY = "Без него агент не видит запуск приложений: паузы и предупреждения не работают.";
    public static final String SETUP_BATTERY = "Работа без ограничений батареи";
    public static final String SETUP_AUTOSTART = "Автозапуск (Xiaomi)";
    public static final String SETUP_NOTIF = "Уведомления";
    public static final String SETUP_LOCATION = "Геолокация";
    public static final String SETUP_OPEN = "Открыть";
    public static final String SETUP_DONE = "Готово";
    public static final String SETUP_CONFIRM = "Я включил";
    // Красные флажки (ADR-013): три пункта, видны, только пока семья включила распознавание
    public static final String SETUP_NACC = "Доступ к уведомлениям";
    public static final String SETUP_NACC_WHY = "Нужен, чтобы телефон видел текст входящих сообщений в мессенджерах и замечал опасные темы. Текст остаётся на телефоне.";
    public static final String SETUP_A11Y = "Служба специальных возможностей RY007";
    public static final String SETUP_A11Y_WHY = "Нужна, чтобы телефон видел текст в окнах мессенджеров, и только их. Пароли она не читает.";
    public static final String SETUP_CONT = "Доступ к контактам";
    public static final String SETUP_CONT_WHY = "Нужен, чтобы заметить, что пишет человек, которого нет в ваших контактах. Контакты остаются на телефоне.";
    public static final String SETUP_RESTRICTED = "Если пункт в настройках неактивен: Настройки, Приложения, RY007, меню с тремя точками, «Разрешить ограниченные настройки».";

    // Экран поддержки при суициде и самоповреждении (ТЗ «Красные флажки»)
    public static final String SUPPORT_TITLE = "Ты не один";
    public static final String SUPPORT_BODY = "Похоже, тебе сейчас очень тяжело. С этим можно справиться вместе. Поговори с родителями или с человеком, которому доверяешь. "
            + "Родители получат сообщение о теме, чтобы поддержать тебя, а не наказать.";
    public static final String SUPPORT_NO_LINE = "Если тебе опасно прямо сейчас, позвони в экстренную службу.";
    public static final String SUPPORT_CALL_EMERGENCY = "Экстренная служба 112";
    public static final String SUPPORT_CLOSE = "Закрыть";
    public static String supportCall(String label, String phone) {
        return (label == null ? "Телефон доверия" : label) + ": " + phone;
    }
    public static final String SUPPORT_NOTIF_TITLE = "Если тебе тяжело";
    public static final String SUPPORT_NOTIF_TEXT = "Нажми: здесь есть кому помочь.";

    public static final String NOT_OWNER = "Агент не назначен владельцем устройства: защита от удаления и меры не работают. Нужна установка по QR при первой настройке телефона.";
    public static final String SAFE_MODE = "Безопасный режим: после сбоев агент держит последнюю рабочую политику.";
    public static final String REVOKED = "Родитель отвязал этот телефон. Меры сняты.";
    public static final String CREDS_UNREADABLE = "Привязка не читается (ключ хранилища сброшен). Нужна новая привязка.";
    public static final String POLICY_UNKNOWN = "Политика ещё не получена: статус неизвестен.";

    public static String enrollError(String code) {
        switch (code == null ? "" : code) {
            case "enroll_code_invalid": return "Код не подходит. Проверьте и введите ещё раз.";
            case "enroll_code_expired": return "Срок кода истёк. Попросите родителя выдать новый.";
            case "rate_limited": return "Слишком много попыток. Подождите минуту.";
            case "bad_server": return "Адрес сервера не подходит: нужен адрес вида https://...";
            case "pin_required": return "В QR нет отпечатка ключа сервера. Привязка остановлена: попросите родителя сделать QR заново.";
            case "pin_mismatch": return "Ключ сервера не совпал с ожидаемым. Привязка остановлена: проверьте QR или адрес.";
            case "bad_key": return "Сервер вернул неверный ключ подписи.";
            case "network": return "Нет связи с сервером. Проверьте интернет и повторите.";
            case "storage": return "Не удалось сохранить привязку на телефоне.";
            default: return "Не удалось привязать (" + code + "). Повторите позже.";
        }
    }

    // --- цель дня (ADR-019) ---------------------------------------------------------------------------------------------
    public static final String GOAL_TITLE_PREFIX = "Цель на сегодня";
    public static final String GOAL_REMEMBER_HINT = "Сначала цель. Помнишь, что нужно сделать?";
    public static final String GOAL_PUZZLE_HINT = "Собери пазл, чтобы открыть приложение. Перетащи части на свои места.";
    public static final String GOAL_HOME = "На главный экран";
    public static final String GOAL_CLAIM = "Я сделал";
    public static final String GOAL_CLAIM_SENT = "Родитель получил просьбу засчитать.";
    public static final String GOAL_MANUAL_DONE = "готово";
    public static final String GOAL_IDLE_NOTE = "Засчитываются только минуты с занятиями: нажатия и движение на экране.";
    public static final String GOAL_ACTIVITY_UNKNOWN = "Проверка занятий сейчас не работает: засчитывается время на экране.";
    public static final String GOAL_SOLVED = "Готово! Открываю.";
    public static final String GOAL_NO_APP = "Приложение не найдено на телефоне.";

    public static String goalOpen(String appLabel) { return "Открыть " + appLabel; }

    public static String goalRemember(int minutes) { return "Да, всё помню, мне на " + minutes + " " + minutesWord(minutes); }

    public static String goalProgressLine(String title, int doneMin, int needMin) { return title + ": " + doneMin + " из " + needMin + " мин"; }

    private static String minutesWord(int n) {
        int m100 = n % 100, m10 = n % 10;
        if (m100 >= 11 && m100 <= 14) return "минут";
        if (m10 == 1) return "минуту";
        if (m10 >= 2 && m10 <= 4) return "минуты";
        return "минут";
    }
}
