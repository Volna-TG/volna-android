package app.volna;

final class ProfileProblem extends IllegalArgumentException {
    final int editOffset;

    ProfileProblem(String message) {
        this(message, -1);
    }

    ProfileProblem(String message, int editOffset) {
        super(message);
        this.editOffset = editOffset;
    }

    static String describe(Throwable error) {
        if (error instanceof ProfileProblem) return error.getMessage();
        if (error instanceof java.net.SocketTimeoutException)
            return "Сервер подписки не ответил вовремя. Проверьте соединение и повторите попытку.";
        if (error instanceof javax.net.ssl.SSLException)
            return "Не удалось проверить защищённое соединение с сервером подписки. Проверьте адрес и дату на телефоне.";
        if (error instanceof java.io.IOException)
            return "Не удалось скачать подписку. Проверьте адрес и подключение к интернету.";
        return "Не удалось сохранить профили на телефоне. Проверьте свободное место и повторите попытку.";
    }
}
