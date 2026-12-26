# XP2NMEA 2.0.0-alpha.1 — X-Plane 12

[Русский](#установка) · [English](#installation)

Плагин передаёт координаты самолёта из X-Plane 12 в [Пронебо](https://t.me/s/pronebo_club)
и [GPS Connector](https://play.google.com/store/apps/details?id=de.pilablu.gpsconnector)
по TCP в формате NMEA 0183. Только для симулятора. Совместимость с приложениями
после переноса на XPPython3 ещё нужно проверить в полёте.

## Установка

1. Установите [XPPython3 4.8.0](https://xppython3.readthedocs.io/en/latest/usage/installation_plugin.html)
   для X-Plane 12. Python 3.12 уже входит в комплект. FlyWithLua и отдельный EXE не нужны.
   При переходе со старой версии закройте
   XP2NMEA.exe и уберите NMEA.lua из FlyWithLua/Scripts.
2. Скопируйте только [PI_XP2NMEA.py](./PI_XP2NMEA.py) в
   `X-Plane 12/Resources/plugins/PythonPlugins/`. Запустите симулятор и загрузите полёт.
3. Откройте **Plugins → XP2NMEA**. Сервер запускается автоматически.
   В меню видны адрес, порт и число TCP-клиентов. **Stop server** отключает клиентов,
   **Start server** запускает сервер снова.
4. Подключите телефон к той же локальной сети. Укажите IPv4 компьютера и порт **10110**.
   До первого подключения плагин предлагает адрес по таблице маршрутизации. При VPN,
   нескольких сетевых картах или надписи **LAN IP** проверьте IPv4 в настройках сети
   компьютера. После подключения меню показывает адрес компьютера, по которому к нему
   подключился последний клиент.

**Пронебо:** Настройки → Настройки ГЛОНАСС / GPS → Внешний GPS и бародатчик →
TCP/UDP IP и порт → Сохранить. Затем ГЛОНАСС / GPS → ⋮ → Вид карты →
Подключить GPS → UDP/TCP GPS. В версии 7.4 отключите автоподключение к внешнему GPS:
без источника приложение может зависнуть. Сделайте резервную копию настроек.

**GPS Connector:** GNSS Input → Select NMEA input source → TCP/IP. Сохраните адрес и порт.
Для подмены местоположения выберите GPS Connector в настройках разработчика Android
и включите Mock location в приложении. После полёта отключите подмену. Доступность
TCP/IP может зависеть от лицензии приложения.

### Проверка и диагностика

- **Clients** показывает число подключений, а не подтверждение приёма GPS. Сверьте
  стоянку на карте и убедитесь, что при рулении координаты меняются.
- **Paused:** плагин сохраняет соединение и последнюю позицию, передаёт нулевую скорость,
  пустой путевой угол и текущее системное UTC. После снятия паузы проверьте движение.
- **Invalid position:** новые сообщения не формируются до восстановления корректных данных.
- Если меню отсутствует, проверьте `XPPython3Log.txt` в корне X-Plane 12. При занятом
  порте закройте другой сервер и нажмите **Start server**.
- При временной задержке плагин пропускает обновления. Если начатую передачу не удаётся
  завершить за 5 секунд, плагин отключает только этого клиента. Подключите его заново.
- Разрешите входящий TCP 10110 для X-Plane только в доверенной частной сети.
  Сервер слушает все IPv4-интерфейсы без пароля; не открывайте порт в интернет.

## Installation

X-Plane 12 only. This plugin streams simulated NMEA 0183 data over TCP.
This alpha has not yet been verified in X-Plane or with either mobile app.

1. Install [XPPython3 4.8.0](https://xppython3.readthedocs.io/en/latest/usage/installation_plugin.html).
   Python 3.12 is bundled. No FlyWithLua or separate executable is required. When upgrading,
   stop XP2NMEA.exe and remove NMEA.lua from FlyWithLua/Scripts.
2. Copy only [PI_XP2NMEA.py](./PI_XP2NMEA.py) to
   `X-Plane 12/Resources/plugins/PythonPlugins/`. Start X-Plane and load a flight.
3. Open **Plugins → XP2NMEA** for server controls, address and client count.
   The server starts automatically. Connect your phone to the same LAN and enter
   the computer's LAN IPv4 address and TCP port **10110**. Initially the address is a routing
   estimate. With a VPN, multiple interfaces or a **LAN IP** placeholder, check your network
   settings. Once connected, the menu shows the local address used by the latest client.

**Pronebo:** Settings → GLONASS / GPS Settings → External GPS and baro sensor →
enter IP and port → Save. Then GLONASS / GPS → ⋮ → Map view → Connect GPS → UDP/TCP GPS.
In 7.4, back up your settings and disable automatic external GPS connection to avoid
freezes when no source is available.

**GPS Connector:** GNSS Input → Select NMEA input source → TCP/IP → enter address and port.
For Android mock locations, select GPS Connector in Developer Options and enable Mock location
in the app. Disable it after flying. TCP/IP may require a license.

### Checks and troubleshooting

- **Clients** counts TCP connections, not successful GPS fixes. Check the parking position
  and watch the aircraft move on the map while taxiing.
- **Paused:** the plugin keeps the connection and last position, reports zero speed,
  blank track and current system UTC. Check that movement resumes after unpausing.
- **Invalid position:** no new messages are generated until input data is valid again.
- If the menu is missing, check `XPPython3Log.txt` in the X-Plane 12 root directory.
  For a busy port, stop the other server and select **Start server**.
- Slow clients may miss updates. If a write cannot complete within 5 seconds, only that
  client is disconnected. Reconnect it to resume streaming.
- Allow inbound TCP 10110 for X-Plane on trusted private networks only. The server listens
  on all IPv4 interfaces without authentication. Do not expose it publicly.

## Протокол / Protocol

- TCP 10110 · ≤ 8 clients · target 10 Hz (frame dependent) · ASCII · XOR checksum · CRLF
- GPRMC, GPGGA, GPGLL, GPVTG, GPHDT, PGRMZ, GPGSA, GPGSV
- Системное UTC / system UTC, not simulator time. Спутники и DOP условные / simulated satellites and DOP.
- Путевой угол / track: `hpath`; истинный курс / heading: `true_psi`; MSL: GGA (m), PGRMZ (ft).
- Тесты без симулятора / tests without X-Plane: `python3 -m unittest -v`.
