# Большая домашняя работа по Kotlin

[Постановка задачи](kotlin-big-homework.md) — потоковый анализатор логов.

В репозитории один Gradle build с двумя подпроектами:

- [`homework`](homework/README.md) — потоковый анализатор с Kotlin DSL, файловыми и HTTP-источниками, правилами и отчётами.
- [`log-server`](log-server/README.md) — готовый локальный HTTP-сервер логов для проверки анализатора.

## Требования

Установленный JDK 21. Gradle 8.14.1 запускается через Wrapper, отдельно устанавливать Gradle не нужно.
Kotlin 2.2.20, kotlinx.coroutines 1.10.2, kotlinx.serialization JSON 1.9.0. Скачивание JDK не настроено.
При первом запуске нужен доступ к репозиториям зависимостей. Затем можно использовать `--offline`.
В IntelliJ IDEA откроем корневой `settings.gradle.kts` как Gradle-проект.

## Сборка

Все команды ниже выполняются из корня репозитория. В Windows используем `gradlew.bat` вместо `./gradlew`.

```bash
./gradlew build
./gradlew :homework:run
./gradlew :log-server:test
```

Сборка запускает тесты анализатора и сервера. Подпроекты собираются независимо, анализатор обращается к серверу по HTTP.

## Локальный пример

В первом терминале:

```bash
./gradlew :log-server:run
```

Во втором:

```bash
curl 'http://127.0.0.1:8080/logs'
curl --get --data-urlencode 'cursor=страница 1 /+?=&' 'http://127.0.0.1:8080/logs'
```

Курсор для следующего запроса берём из `nextCursor` ответа, не вычисляем самостоятельно.
Специальные символы в курсоре намеренны: они проверяют корректное кодирование query-параметра.
При `done=true` источник завершён. Ctrl+C останавливает сервер.

В `homework/examples/application.ndjson` есть отдельный файловый источник для совместного примера с HTTP.

```bash
./gradlew :homework:run --args='--demo combined --report-file reports/progress.jsonl'
```

Обычный `./gradlew :homework:run` анализирует только пример файла. Все примеры и параметры описаны в [README анализатора](homework/README.md).

## Другие сценарии

```bash
./gradlew :log-server:run --args='--scenario empty'
./gradlew :log-server:run --args='--scenario retry --failure-status 429 --failures 2'
./gradlew :log-server:run --args='--scenario slow --delay-ms 2000'
./gradlew :log-server:run --args='--scenario endless'
./gradlew :log-server:run --args='--input homework/examples/application.ndjson --page-size 1 --port 8081'
./gradlew :log-server:run --args='--help'
```

Сценарии запускаются по отдельности. Полный протокол, сценарии ошибок и правила сброса состояния описаны
в [README сервера](log-server/README.md).
