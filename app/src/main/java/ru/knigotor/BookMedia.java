package ru.knigotor;

import ru.knigotor.core.Inpx;

import java.util.Locale;

final class BookMedia {
    static final String[] AUDIO_EXTENSIONS =
            {"mp3", "m4a", "m4b", "flac", "ogg", "oga", "opus", "wav", "aac", "wma"};

    private BookMedia() {}

    static String extension(String path) {
        int dot = path.lastIndexOf('.');
        if (dot <= path.lastIndexOf('/') || dot < 0) return "";
        String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        return ext.matches("[a-z0-9]{1,8}") ? ext : "";
    }

    static boolean audio(Inpx.Book book) {
        return mime(extension(book.file)).startsWith("audio/");
    }

    static boolean convertible(Inpx.Book book) {
        return extension(book.file).equals("fb2");
    }

    static String mime(String ext) {
        switch (ext) {
            case "mp3": return "audio/mpeg";
            case "m4a":
            case "m4b": return "audio/mp4";
            case "flac": return "audio/flac";
            case "ogg":
            case "oga":
            case "opus": return "audio/ogg";
            case "wav": return "audio/wav";
            case "aac": return "audio/aac";
            case "wma": return "audio/x-ms-wma";
            case "epub": return "application/epub+zip";
            case "fb2": return "application/x-fictionbook+xml";
            case "pdf": return "application/pdf";
            case "txt": return "text/plain";
            case "html":
            case "htm": return "text/html";
            case "djvu":
            case "djv": return "image/vnd.djvu";
            case "mobi": return "application/x-mobipocket-ebook";
            case "zip": return "application/zip";
            default: return "application/octet-stream";
        }
    }
}
