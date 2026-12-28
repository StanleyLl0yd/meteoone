# MeteoOne Privacy Policy

Effective date: 2026-09-21

This policy describes the current MeteoOne Android application source, package `com.sl.meteoone`, after completion of M4 Verification Engine. The published `0.2.0-alpha.1` build predates the M4 verification-data flow described below.

## Location

MeteoOne does not request location automatically when the app starts. Approximate location is requested only after the user explicitly chooses the location action.

The app requests Android `ACCESS_COARSE_LOCATION` only. It does not request `ACCESS_FINE_LOCATION`.

A location returned by Android is immediately normalized to MeteoOne's canonical 0.1-degree forecast grid before it is used as the forecast target. The raw device latitude and longitude are not persisted and are not used as forecast-cache keys.

## Data stored on the device

MeteoOne stores the minimum state needed for its offline-first forecast behavior:

- the active privacy-reduced 0.1-degree forecast-grid coordinate;
- the active time-zone identifier;
- cached fused forecast snapshots, per-source/model comparison evidence, failed-source identities, and forecast provenance/freshness information;
- bounded local verification forecast history (including exact official source captures and recent individual archive cycles) plus public observation-station metadata and weather observations used to evaluate model skill.

The current alpha location flow does not persist device elevation for the active target.

Cached snapshots are keyed by privacy-reduced forecast-grid coordinates. Changing the active target does not necessarily delete previously cached snapshots for other grid coordinates.

Android backup is disabled for the application. Clearing MeteoOne's app storage or uninstalling the app removes its locally stored application data subject to normal Android platform behavior.

## Network requests and weather providers

MeteoOne obtains forecast data over HTTPS from weather-data services, including Open-Meteo and direct official-source paths for NOAA/NCEP GFS, ECMWF IFS Open Data, and DWD ICON Open Data. M4 also retrieves public surface-station observations over HTTPS from NOAA/NCEI Global Historical Climatology Network hourly (GHCNh), including NOAA's public Open Data Dissemination archive hosted on AWS, for on-device forecast verification. MeteoOne also retrieves recent public SYNOP observations from the WMO WIS2 Global Cache hosted on AWS, where a locally eligible station is available.

Where a forecast-provider request needs a location, MeteoOne may send the privacy-reduced forecast-grid coordinate and related forecast request parameters. MeteoOne does not send the raw device latitude or longitude to forecast providers. GHCNh station selection is performed locally against the privacy-reduced coordinate; GHCNh data requests identify public stations/years or public station-code prefixes when checking available annual files, rather than sending the device coordinate. WIS2 likewise selects from a bundled public station catalogue locally and requests public national-centre/station identifiers and UTC dates/times, which may indirectly indicate the approximate forecast area. No raw device coordinate is sent to WIS2.

Historical verification can request individual archived runs from the Open-Meteo Single Runs API using the same reduced forecast grid and run time. The existing per-refresh archive request budget and local retention remain bounded. Public model publication metadata is retrieved at fixed endpoints without any location or user data, at most four requests per hour of an active process; no new recipient, permission, persistent telemetry or automatic upload is introduced.

As with any Internet request, an external service can receive ordinary transport metadata such as the public IP address used for the connection. Processing and retention performed by an external weather provider is governed by that provider's own terms and privacy practices.

## Accounts, advertising, and analytics

The current application source has no MeteoOne account system, advertising SDK, analytics SDK, or behavioral-tracking SDK. It contains no mechanism for selling user data.

For an explicit manual forecast refresh, the app may keep the latest complete aggregate elapsed-time measurement in process memory until cleared, replaced or the app process ends. The measurement distinguishes repository completion, observation of the committed cache snapshot, forecast-content composition, and aggregate internal lock/local evidence/current acquisition/fusion/cache write durations. When the user explicitly copies the passive report, foreground source evidence may also include provider/model identifiers, acquisition outcome, horizon eligibility, elapsed and completion durations, and a first encountered fixed failure stage/reason and HTTP status for an unsuccessful or horizon-ineligible source. These fields contain no request URLs, exception text or response bodies. No coordinates or snapshot identity are exported, and no timing telemetry is persisted or automatically uploaded.

## Permissions

The alpha application uses:

- `INTERNET` to retrieve weather data;
- `ACCESS_COARSE_LOCATION` to obtain an approximate location after an explicit user action.

No fine-location permission is requested.

## Contact

For privacy questions or a report about the application's privacy behavior, use the public MeteoOne repository issue tracker:

https://github.com/StanleyLl0yd/meteoone/issues

Store-console developer/legal contact information is maintained separately by the distributor account holder.

## Changes

If MeteoOne's data behavior changes, this policy must be updated before a release containing that change is distributed.

---

# Политика конфиденциальности MeteoOne

Дата вступления в силу: 21 сентября 2026 года

Эта политика описывает текущий исходный код Android-приложения MeteoOne с пакетом `com.sl.meteoone` после завершения M4 Verification Engine. Опубликованная сборка `0.2.0-alpha.1` создана до появления описанного ниже потока данных M4 для проверки прогноза.

## Местоположение

MeteoOne не запрашивает местоположение автоматически при запуске. Приблизительное местоположение запрашивается только после явного действия пользователя.

Приложение запрашивает только Android-разрешение `ACCESS_COARSE_LOCATION`. Разрешение `ACCESS_FINE_LOCATION` не запрашивается.

Координата, полученная от Android, сразу нормализуется до канонической сетки прогноза MeteoOne с шагом 0,1° до использования в качестве цели прогноза. Исходные широта и долгота устройства не сохраняются и не используются как ключи кэша прогноза.

## Данные, сохраняемые на устройстве

MeteoOne хранит минимальный набор данных, необходимый для offline-first работы прогноза:

- активную координату сетки прогноза с пониженной точностью 0,1°;
- идентификатор часового пояса активной цели;
- кэшированные объединённые прогнозы, данные отдельных источников/моделей для сравнения, идентификаторы недоступных источников, а также сведения о происхождении и актуальности прогноза;
- ограниченную по сроку локальную историю прогнозов для проверки (включая запуски официальных источников с точной идентификацией и дополнительные недавние архивные циклы), метаданные публичных метеостанций и погодные наблюдения, используемые для оценки качества моделей.

Текущий alpha-сценарий определения местоположения не сохраняет высоту устройства для активной цели.

Кэш прогнозов привязан к координатам сетки с пониженной точностью. Смена активного места не обязательно удаляет ранее сохранённые прогнозы для других координат сетки.

Резервное копирование Android для приложения отключено. Очистка данных приложения или удаление MeteoOne удаляет локально сохранённые данные приложения в соответствии с обычным поведением Android.

## Сетевые запросы и поставщики погодных данных

MeteoOne получает прогнозы по HTTPS от погодных сервисов, включая Open-Meteo и прямые официальные источники NOAA/NCEP GFS, ECMWF IFS Open Data и DWD ICON Open Data. M4 также получает по HTTPS публичные станционные наблюдения NOAA/NCEI Global Historical Climatology Network hourly (GHCNh), в том числе из официального публичного архива NOAA Open Data Dissemination на AWS, для локальной проверки прогноза. При наличии подходящей станции MeteoOne также получает свежие публичные наблюдения SYNOP из глобального кеша WMO WIS2 на AWS.

Если запрос к поставщику прогноза требует местоположение, MeteoOne может передавать координату сетки прогноза с пониженной точностью и связанные параметры запроса. Исходные широта и долгота устройства поставщикам прогноза не передаются. Выбор станции GHCNh выполняется локально по координате с пониженной точностью; запросы данных GHCNh указывают публичную станцию и год либо публичный префикс кода станции для проверки наличия годовых файлов, а не координату устройства. Станции WIS2 также выбираются локально из встроенного публичного каталога. Запросы содержат публичные идентификаторы национальной службы и станции, даты и время UTC, которые могут косвенно указывать на приблизительный район прогноза. Исходная координата устройства в WIS2 не передаётся.

При проверке прогнозов приложение может получать отдельные архивные запуски через Open-Meteo Single Runs API, используя ту же координату сетки с пониженной точностью и время запуска. Сохраняются ограничения на число архивных запросов за обновление и сроки локального хранения. Публичные метаданные публикации моделей запрашиваются по фиксированным адресам без координат или пользовательских данных, не более четырёх запросов в час в активном процессе. Новые получатели данных, разрешения, сохраняемая телеметрия и автоматическая отправка отчётов не добавляются.

Как и при любом интернет-соединении, внешний сервис может получать обычные транспортные метаданные, например публичный IP-адрес соединения. Обработка и сроки хранения данных внешним поставщиком определяются его собственными условиями и политикой конфиденциальности.

## Аккаунты, реклама и аналитика

В текущем исходном коде приложения нет системы аккаунтов MeteoOne, рекламного SDK, SDK аналитики или SDK поведенческого трекинга. В нём нет механизма продажи пользовательских данных.

При явном ручном обновлении прогноза приложение может хранить последний полный набор агрегированных замеров времени в памяти процесса до очистки, замены или завершения процесса. Замеры различают завершение работы репозитория, получение сохранённого снимка прогноза, композицию интерфейса и агрегированные длительности ожидания блокировки, чтения локальных данных проверки, получения актуального прогноза, объединения и записи кэша. При явном копировании пассивного отчёта сведения об источниках также могут включать идентификаторы поставщика и модели, результат получения данных, пригодность горизонта, длительность и время завершения, а для неуспешного или непригодного источника — первую зафиксированную категорию этапа и причины ошибки и код HTTP. Эти поля не содержат URL запросов, текстов исключений или тел ответов. Координаты и идентификаторы снимков не экспортируются, данные замеров не сохраняются на диске и не отправляются автоматически.

## Разрешения

Alpha-версия использует:

- `INTERNET` для получения погодных данных;
- `ACCESS_COARSE_LOCATION` для получения приблизительного местоположения после явного действия пользователя.

Разрешение на точное местоположение не запрашивается.

## Контакты

Для вопросов о конфиденциальности или сообщений о поведении приложения используйте публичный issue tracker MeteoOne:

https://github.com/StanleyLl0yd/meteoone/issues

Контактные и юридические данные разработчика для магазина указываются отдельно владельцем аккаунта распространения.

## Изменения

Если работа MeteoOne с данными изменится, эта политика должна быть обновлена до публикации релиза с такими изменениями.
