package ru.knigotor;

import java.util.regex.Pattern;

/** Translate stable legacy diagnostics at the UI boundary, not inside the format parsers. */
final class UiErrors {
    private static final Pattern CYRILLIC = Pattern.compile("[\u0400-\u052F]");
    private UiErrors() {}

    static String describe(String message, String fallback) {
        if (message == null || message.trim().isEmpty()) return fallback;
        String known = describeKnown(message, null);
        if (known != null) return known;
        // Some legacy parsers expose free-form diagnostics. Avoid mixing them into English UI.
        return UiLanguage.ENGLISH.equals(UiLanguage.locale().getLanguage())
                && CYRILLIC.matcher(message).find() ? fallback : message;
    }

    static String describeKnown(String message, String fallback) {
        if (message == null) return fallback;
        switch (message) {
            case "Не удалось защитить пароль OPDS. Проверь доступность хранилища ключей.": return UiLanguage.text(R.string.error_opds_password_protect);
            case "Не удалось прочитать защищённый пароль OPDS. Если проблема повторяется, добавь каталог заново.": return UiLanguage.text(R.string.error_opds_password_read);
            case "Нужен URL каталога HTTP(S).": return UiLanguage.text(R.string.error_opds_url);
            case "Для OPDS с логином или паролем нужен адрес https://.": return UiLanguage.text(R.string.error_opds_https);
            case "Имя пользователя не может содержать двоеточие.": return UiLanguage.text(R.string.error_opds_username_colon);
            case "Для пароля OPDS нужен логин. Добавь каталог заново.": return UiLanguage.text(R.string.error_opds_username);
            case "Сервер отклонил доступ. Проверьте данные входа.": return UiLanguage.text(R.string.error_opds_access);
            case "Нужна корректная magnet-ссылка.": return UiLanguage.text(R.string.error_torrent_magnet_invalid);
            case "В magnet-ссылке нет корректного идентификатора раздачи.": return UiLanguage.text(R.string.error_torrent_magnet_id);
            case "Для импорта magnet нужен идентификатор BitTorrent v1 (btih).": return UiLanguage.text(R.string.error_torrent_magnet_v1);
            case "Не удалось получить метаданные magnet. Проверь подключение и наличие пиров.": return UiLanguage.text(R.string.error_torrent_magnet_peers);
            case "Загрузка остановилась: нет пиров с нужным куском или данные не поступают": return UiLanguage.text(R.string.error_torrent_no_data);
            case "Нужен .torrent BitTorrent v1 или гибрид v1/v2.": return UiLanguage.text(R.string.error_torrent_v1);
            case "В этой версии размер торрент-блока ограничен 32 МиБ.": return UiLanguage.text(R.string.error_torrent_piece_limit);
            case "Повреждённый или неподдерживаемый файл .torrent.": return UiLanguage.text(R.string.error_torrent_bad_file);
            case "Не найдено .torrent, INPX или magnet-ссылок.": return UiLanguage.text(R.string.error_torrent_no_sources);
            case "Файл источников пуст или превышает 128 МиБ.": return UiLanguage.text(R.string.error_torrent_input_size);
            case "В каталоге INPX отсутствуют записи .inp.": return UiLanguage.text(R.string.error_inpx_no_entries);
            case "Эта сборка не распаковывает RAR. Нужна сборка с поддержкой RAR.": return UiLanguage.text(R.string.error_rar_unavailable);
            case "Архив RAR зашифрован.": return UiLanguage.text(R.string.error_rar_encrypted);
            case "Многотомные архивы RAR не поддерживаются.": return UiLanguage.text(R.string.error_rar_multipart);
            case "Для этого архива нужна поддержка RAR5. Сейчас доступен RAR4.": return UiLanguage.text(R.string.error_rar_v5);
            case "Запись ZIP зашифрована.": return UiLanguage.text(R.string.error_zip_encrypted);
            case "Образ использует только UDF. Для выборочного чтения нужен ISO 9660 или Joliet.": return UiLanguage.text(R.string.error_iso_udf);
            default: return fallback;
        }
    }
}
