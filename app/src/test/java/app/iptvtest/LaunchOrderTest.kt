package app.iptvtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lançamentos: sempre na ordem da lista, em qualquer idioma, por mais que o app sorteie o resto. */
class LaunchOrderTest {
    private fun item(id: Int, cat: String, added: Long) =
        RawItem(id = "$id", name = "Filme Numero ${words[id % 100]}", image = "http://x/$id.jpg", cats = listOf(cat), ext = "mp4", year = "2026", rating = 7f, added = added, plot = "", genre = "", tmdb = "", arch = 0)

    private val words = List(100) { i -> "Titulo" + ('A' + i / 26) + ('a' + i % 26) + "x" }

    private fun shelf(cats: List<String>, items: List<RawItem>, seed: Long): List<String> {
        val c = Organizer.build(cats.mapIndexed { i, n -> Category("$i", n) }, emptyList(), emptyList(), items, emptyList(), emptyList())
        return Shelves.buildAll(c, seed).movies.first { it.name == "Lançamentos" }.reshuffled().all.map { it.versions[0].id }
    }

    @Test
    fun ordemDaLista() {
        for (name in listOf("FILMES | LANÇAMENTOS", "EN - NEW RELEASE", "ES - ESTRENOS", "FR - NOUVEAUTÉS", "IT - NOVITÀ", "DE - NEUHEITEN", "NL - NIEUWE FILMS", "NORDIC FILM NEW RELEASE")) {
            val newestFirst = (1..12).map { item(it, "0", 5000L - it) }
            for (seed in 1L..5L) assertEquals(name, (1..12).map { "$it" }, shelf(listOf(name), newestFirst, seed))
            // lista que vem do mais velho para o mais novo: vira
            val oldestFirst = (1..12).map { item(it, "0", 1000L + it) }
            assertEquals(name, (12 downTo 1).map { "$it" }, shelf(listOf(name), oldestFirst, 3))
            // sem data (lista M3U): exatamente como veio
            assertEquals(name, (1..12).map { "$it" }, shelf(listOf(name), (1..12).map { item(it, "0", 0L) }, 9))
        }
    }

    @Test
    fun naoConfunde() {
        for (name in listOf("QC - FILMS NOUVELLE VERSION", "TOP MOVIES", "NEW YORK STORIES", "FR - FILM 2024")) {
            val c = Organizer.build(listOf(Category("0", name)), emptyList(), emptyList(), (1..12).map { item(it, "0", 0L) }, emptyList(), emptyList())
            assertTrue(name, c.movies.none { it.launch })
        }
    }
}
