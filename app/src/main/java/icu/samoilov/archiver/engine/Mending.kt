package icu.samoilov.archiver.engine

/** What the core says of protected files and of what it pulls out of broken ones. See core/src/main.rs. */
object Mending {
    enum class Health { Whole, Damaged, Missing }
    class Item(val name: String, val health: Health, val slices: Long, val lost: Long)
    /** @property can all of it can be worked out again, [needed] blocks of the [spare] there are */
    class State(val items: List<Item>, val can: Boolean, val needed: Long, val spare: Long, val written: List<String>, val problems: List<String>) {
        val whole get() = items.all { it.health == Health.Whole }
    }
    /** @property file its name in the folder, @property name the one it had inside, if anybody knows */
    class Piece(val whole: Boolean, val offset: Long, val size: Long, val type: String, val file: String, val name: String)

    class Reader {
        private val items = mutableListOf<Item>()
        private val written = mutableListOf<String>()
        private val problems = mutableListOf<String>()
        private var can = false
        private var needed = 0L
        private var spare = 0L
        fun add(fields: List<String>) {
            when (fields[0]) {
                "F" -> items += Item(fields[4], when (fields[1]) { "w" -> Health.Whole; "d" -> Health.Damaged; else -> Health.Missing }, fields[2].toLong(), fields[3].toLong())
                "R" -> { can = fields[1] == "yes"; needed = fields[2].toLong(); spare = fields[3].toLong() }
                "W" -> written += fields[1]
                "X" -> problems += fields[1]
            }
        }
        fun done() = State(items, can, needed, spare, written, problems)
    }

    fun piece(fields: List<String>, name: (String) -> String) =
        Piece(fields[1] == "w", fields[2].toLong(), fields[3].toLong(), fields[4], fields[5], if (fields[6] == "r") name(fields[7]) else fields[7])
}
