package ru.hse.logs

/** Entry point for the student's implementation. No processing is implemented yet. */
fun main(args: Array<String>) {
    require(args.isEmpty() || args.contentEquals(arrayOf("--help"))) {
        "Каркас пока поддерживает только --help; аргументы запуска добавьте в своей реализации."
    }
    println("Потоковый анализатор логов — каркас большой домашней работы.")
    println("Реализуйте DSL, источники, обработку и отчёты по kotlin-big-homework.md.")
    println("HTTP-источник: запустите ./gradlew :log-server:run из корня репозитория.")
}
