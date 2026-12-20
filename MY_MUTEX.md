# Ревью исходного MyMutex

[К сравнению с GraphMutex](README.md) · [Снимок форка с исправлениями и 16 тестами](https://github.com/IRus/currently-secret-bug/tree/390ae813d3840cb8508c210da5063b28eec933fc)

В [исходной версии 59a10ef](https://github.com/lounres/currently-secret-bug/tree/59a10ef3216c4ab526edbefe0b497637002cf2ad) Lincheck воспроизвёл три сценария с предикатом `{ a, b -> (a and b) != 0 }` для целочисленных масок ресурсов. В форке все три проходят. Первый результат зависит от контракта `tryLockingBy`. Два других показывают, как владелец может удерживать ссылку на отменённый запрос.

## 1. Два отказа при одном свободном ресурсе

[Тест и последовательная модель](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/MutexLincheckTest.kt#L33-L68) · [Исходный tryLockingBy][old-try] · [Исправление](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/main/kotlin/main.kt#L183-L217)

Удерживаем `1`. Два потока одновременно вызывают `tryLockingBy(3)` и `tryLockingBy(2)`. Lincheck нашёл такой порядок событий.

| Шаг | Поток A | Поток B |
| --- | --- | --- |
| 1 | Добавляет `3` в список до проверки конфликта с `1` | |
| 2 | | Добавляет `2`, видит конфликт с `3`, удаляет `2` и возвращает `null` |
| 3 | Видит конфликт с `1`, удаляет `3` и возвращает `null` | |

**При строгом контракте эта история нелинеаризуема.** В любом из двух последовательных порядков запрос `3` получает отказ из-за `1`, а `2` успешно захватывает свободный ресурс. Если API допускает ложные отказы, наблюдаемый результат допустим. Само взаимное исключение в этом сценарии сохраняется.

В форке выбран строгий контракт. Сначала проверяем конфликты, затем публикуем узел через `compareAndSet` (CAS) головы списка. При проигрыше CAS проверяем новые узлы до уже изученной части списка. Если прежняя голова удалена и граница не найдена, обходим список до конца. Это проверяет [тест конкурентной вставки](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/MutexTest.kt#L28-L55).

## 2. Отмена между вставкой ссылки и её подтверждением

[Сценарии Lincheck](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/CancellationLincheckTest.kt#L56-L81) · [Проверка оставшейся ссылки](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/CancellationLincheckTest.kt#L39-L54) · [Исправление регистрации и переноса](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/main/kotlin/main.kt#L274-L313)

В обоих сценариях [отдельный поток отменяет корутину](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/CancellationLincheckTest.kt#L13-L37). Предикат только сравнивает маски. После завершения обоих потоков Lincheck получил `retained() == true`.

### При регистрации

1. Владелец удерживает `1`. Запрос `3` [добавляет ссылку на себя в список зависимых запросов владельца][old-register].
2. До CAS на строке 238 другой поток отменяет `3`. [Обработчик отмены][old-handler] вызывает [release()][old-release]. В `dependency` пока лежит `DependenceWrapper(null)`, поэтому удалять по этой ссылке нечего.
3. CAS на строке 238 возвращает `false`. Регистрация завершается, а добавленная на строке 236 ссылка остаётся у владельца.

### При переносе

Удерживаем `1`, затем `2`. Запрос `3` ждёт на `2`. При освобождении `2` алгоритм [добавляет новую ссылку на запрос в список владельца 1][old-transfer]. Отмена успевает удалить старую зависимость. CAS на строке 354 проигрывает, новая ссылка остаётся.

В обоих случаях от владельца по цепочке `dependentHead → DependenceNode.actualDependent` доступен [узел отменённого запроса с continuation][old-node]. Такие ссылки могут накапливаться у долгоживущего владельца. Тест проверяет достижимость узла. Этот результат сам по себе не означает зависания корутины.

В форке каждая регистрация создаёт уникальную ссылку. После публикации алгоритм проверяет, не завершилась ли одна из сторон. Откат, отмена и передача ожидания конкурируют за право забрать эту ссылку ровно один раз.

## Как воспроизвести

Команды выполняются из корня репозитория. [Сборка](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/build.gradle.kts#L9-L34) использует GraalVM 17.

```sh
fixed=$(mktemp -d)
git archive 390ae81 | tar -x -C "$fixed"
sh gradlew -p "$fixed" test
```

Чтобы запустить только три сценария на оригинале, скопируйте тесты и сборку из того же коммита во временный каталог и замените там один файл. Рабочее дерево останется без изменений.

```sh
original=$(mktemp -d)
git archive 390ae81 | tar -x -C "$original"
git show 59a10ef:src/main/kotlin/main.kt > "$original/src/main/kotlin/main.kt"
sh gradlew -p "$original" test --tests MutexLincheckTest --tests CancellationLincheckTest
```

Ожидаются три падения. Трассы Lincheck доступны в `$original/build/reports/tests/test/index.html`. На `390ae81` проходят все 16 тестов.

| Что ещё проверяется | Где смотреть |
| --- | --- |
| Передача блокировки после освобождения двух ресурсов, отмена до возобновления | [WaiterLincheckTest](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/WaiterLincheckTest.kt#L8-L67) |
| Порядок ожидания, независимые запросы, повторный `release()` | [MutexTest](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/MutexTest.kt#L57-L138) |
| Пересекающиеся маски и отмена на `Dispatchers.Default` | [Стресс-тест](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/MutexTest.kt#L183-L213) |
| Защита при исключении из предиката, за пределами контракта | [Три теста обработки ошибок](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/test/kotlin/MutexTest.kt#L140-L181) |

Lincheck 4.0 исследует 32 сценария с лимитом 100 запусков каждого и два сценария отмены с лимитом 1000. Используется последовательная согласованность. В тесте приостановки Lincheck выдал предупреждения о смещении поля `arg$1`. [Исходный цикл с семью корутинами](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/main/kotlin/main.kt#L470-L491) прошёл 250 000 итераций на каждой версии без зависаний. Эти проверки не доказывают прогресс при любом расписании потоков.

## Производительность

[Нагрузки](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/jmh/kotlin/bench/Workload.kt#L14-L56) · [Параметры JMH](https://github.com/IRus/currently-secret-bug/blob/390ae813d3840cb8508c210da5063b28eec933fc/src/jmh/java/bench/MutexBenchmark.java#L6-L29) · [Версия форка для замеров](https://github.com/IRus/currently-secret-bug/tree/1db5efe2c779c43584c67269410a4430c3943c6a)

```sh
sh gradlew -p "$fixed" jmh --args="-prof gc -foe true -rf json -rff build/results.json"
sh gradlew -p "$original" jmh --args="-prof gc -foe true -rf json -rff build/results.json"
```

Обе команды используют временные каталоги из предыдущего раздела. Задача `jmh` запускается независимо от тестов.

| Сценарий | Оригинал, нс/оп | Форк, нс/оп | Оригинал, Б/оп | Форк, Б/оп |
| --- | ---: | ---: | ---: | ---: |
| `rejected` — отказ на первом конфликте | 81,4 ± 5,8 | 5,8 ± 1,1 | 352 | ≈0 |
| `uncontended` — захват и освобождение | 115,1 ± 29,4 | 85,1 ± 23,5 | 352 | 288 |
| `scan32` — обход 32 совместимых владельцев | 394,5 ± 61,5 | 519,2 ± 49,8 | 352 | 320 |
| `shared` — один ключ | 539,4 ± 110,3 | 518,7 ± 36,9 | 1033 | 581 |
| `distinct` — разные ключи | 510,3 ± 34,7 | 465,5 ± 78,8 | 368 | 317 |
| `standardUncontended` — стандартный Mutex без конкуренции | 18,8 ± 4,5 | 21,6 ± 2,1 | ≈0 | ≈0 |
| `standardShared` — стандартный Mutex с одним ключом | 199,3 ± 17,2 | 195,6 ± 38,3 | 67 | 58 |

**Наиболее устойчивый выигрыш — немедленный отказ.** Проверка до публикации позволяет обойтись без создания узла. На общем ключе объём аллокаций снизился на 44%, а интервалы времени перекрываются.

- В отдельной серии на трёх JVM `distinct` занял 527 ± 13 нс/оп на оригинале, 621 ± 59 при полном повторном обходе и 500 ± 70 после [пропуска проверенной части списка](https://github.com/IRus/currently-secret-bug/commit/1db5efe2c779c43584c67269410a4430c3943c6a).
- В трёх дополнительных парах запусков `scan32` результат поменял направление. Средние по JVM для оригинала составили 574, 434 и 392 нс/оп, для форка — 459, 403 и 326. Устойчивого изменения скорости установить не удалось.

JMH 1.37, macOS ARM64, GraalVM Community 17.0.9, Kotlin 2.5.0, kotlinx.coroutines 1.11.0. Для каждой строки использованы две JVM с кучей 512 МиБ, три итерации прогрева и пять измерений по секунде. В таблице приведены среднее время с доверительным интервалом JMH 99,9% и объём аллокаций по данным GC-профайлера. Для `shared`, `distinct` и `standardShared` семь корутин на `Dispatchers.Default` делают по 512 инкрементов. Время всей серии, включая планирование, делится на число операций. Задержка отдельной корутины не измерялась.

### Стоимость алгоритма

Поиск конфликта линеен по числу более ранних запросов. При `d` зависимых и `n` более ранних запросах один `release()` может вызвать предикат до `d × n` раз без учёта повторов. Число попыток CAS до публикации не ограничено. При каскаде исключений из предиката возможны вложенные вызовы `release()` без ограничения глубины.

В форке [удалены атомики tail и dependentTail](https://github.com/IRus/currently-secret-bug/commit/31bc10bafe0d847b48527a50588aee17d7a58a4c). Обход обоих списков начинается с головы. Обратная ссылка нужна для обхода удалённых узлов, а замыкающий служебный узел никогда не удаляется.

[old-try]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L199-L218
[old-handler]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L186-L197
[old-register]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L228-L245
[old-release]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L306-L315
[old-transfer]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L345-L364
[old-node]: https://github.com/lounres/currently-secret-bug/blob/59a10ef3216c4ab526edbefe0b497637002cf2ad/src/main/kotlin/main.kt#L254-L263
