# Потоковый анализатор логов

Анализатор читает файлы JSON Lines и HTTP-страницы, применяет правила Kotlin DSL и выводит результаты по мере обработки. API DSL задан в [постановке](../kotlin-big-homework.md).

## Запуск

Команды выполняются из корня репозитория с JDK 21.

```bash
./gradlew :homework:run
./gradlew :homework:run --args='--demo follow --file homework/examples/application.ndjson'
./gradlew :homework:run --args='--demo combined --url http://127.0.0.1:8080/logs --report-file reports/progress.jsonl'
./gradlew :homework:run --args='--help'
./gradlew :homework:test
```

Доступны `file` для однократного чтения файла, `follow` для слежения за дописью, `http` для опроса сервера и `combined` для совместного чтения файла и HTTP. По умолчанию запускается `file` с `homework/examples/application.ndjson`. Для `http` и `combined` запусти [сервер логов](../log-server/README.md) в отдельном терминале. Адрес по умолчанию `http://127.0.0.1:8080/logs`. Ctrl+C останавливает слежение и опрос.

Демонстрационные анализаторы считают ошибки по сервисам и выводят медленные запросы. После каждых двух записей анализатора `slow_requests` формируется снимок со значением `total`, каждые две секунды запрос идёт к обоим анализаторам за статистикой. Оба отчёта по умолчанию идут в `stderr`. С `--report-file` отчёт по числу записей идёт в указанный файл.

## Своя конфигурация

Собери описания в Kotlin-функциях и передай их в suspend-функцию `runLogAnalyzer`. Она принимает `sources`, `analyzers` и необязательные `reports`.

```kotlin
suspend fun analyzeFile(pathToLogs: String) {
    val inputs = sources {
        file("application") {
            path = pathToLogs
            invalid = SKIP
        }
    }
    val processing = analyzers {
        analyzer("errors") {
            val total = variable("total", 0L)
            on("errors") { R.stringOrNull("level") == "ERROR" } action {
                total.value++
                countBy("services", R.string("service"))
            }
            END {
                print("Total:", total.value)
                report("services")
            }
        }
    }
    val reporting = reports {
        report("details") {
            analyzers("errors")
            variables("total")
            counters("services")
            afterEach(100)
            file("reports/errors.jsonl")
        }
    }
    runLogAnalyzer(inputs, processing, reporting)
}
```

| Источник | Обязательная настройка | Значения по умолчанию |
|---|---|---|
| `file` | `path` | `mode = ONCE`, `invalid = FAIL` |
| `http` | `url` | `poll = 2.seconds`, `timeout = 5.seconds`, `maxResponseBytes = 1048576`, `invalid = FAIL`, `retry { attempts = 0; delay = 1.seconds }` |

Номера записей начинаются с 1 и отражают позицию во входе, включая пропущенные записи. Число обработанных записей в снимке учитывает только корректные записи, полученные анализатором. Для файла в диагностике также указывается номер строки.

## Вывод

`print` и `report(name)` пишут в `stdout` строки с табуляцией между полями. Внутри поля обратная косая черта, табуляция и переводы строк экранируются как `\\`, `\t`, `\r` и `\n`. Диагностика идёт в `stderr`.

Настраиваемые отчёты используют JSON Lines. Каждый снимок содержит `report`, `analyzer`, `processed` и объекты `variables` и `counters`, если они выбраны. Явно выбранный счётчик без значений представлен как `{}`. Конечные числа передаются как числа JSON, `NaN` и бесконечности как строки.

```json
{"report":"details","analyzer":"errors","processed":100,"variables":{"total":3},"counters":{"services":{"billing":2,"orders":1}}}
```

Путь отчёта может быть общим для нескольких конфигураций. Перед запуском файл очищается один раз, следующие снимки дописываются. Совпадения с входным файлом проверяются до открытия получателей.
