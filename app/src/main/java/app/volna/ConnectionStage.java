package app.volna;

enum ConnectionStage {
 OFF("Не подключено", "Подключить"),
 STARTING("Запускаем прокси", "Подключаемся…"),
 ROUTING("Прокси запущен", "Ищем маршрут"),
 WAITING("Ждём Telegram", "Ждём Telegram"),
 ACTIVE("Telegram передаёт данные", "Telegram на связи"),
 IDLE("Telegram подключался", "Прокси готов"),
 ERROR("Нет соединения", "Подробнее");

 final String label, widgetLabel;
 ConnectionStage(String label, String widgetLabel) {
  this.label = label;
  this.widgetLabel = widgetLabel;
 }

 static ConnectionStage current(android.content.Context context) {
  LinkService service = LinkService.live;
  if (service != null) return service.stage;
  return Prefs.get(context).getString("last_error", "").isEmpty() ? OFF : ERROR;
 }
}
