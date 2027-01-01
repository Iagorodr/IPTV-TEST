package app.iptvtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Arábia Saudita: quem escolhe Al-Nassr ou Al-Hilal acompanha as três competições, e elas aparecem em todo lugar. */
class SaudiTest {
    private val slugs = listOf("ksa.1", "ksa.kings.cup", "afc.champions")

    @Test
    fun timeSauditaJogaAsTres() {
        val sa = SportsData.country("sa")
        assertNotNull(sa)
        assertEquals(slugs, SportsData.clubLeagues(sa!!, "ksa.1"))
        assertTrue("afc.asian.cup" in SportsData.nationalLeagues(sa))
    }

    @Test
    fun apareceNosJogosDoDiaENaEscolha() {
        assertTrue(SportsData.popularLeagues.containsAll(slugs))
        assertTrue(SportsData.leagueGroups.flatMap { it.second }.containsAll(slugs))
        for (s in slugs) assertTrue(s, SportsData.leagueLabel(s, s) != s)
    }

    @Test
    fun todaLigaDaEscolhaTemNome() {
        for (s in SportsData.leagueGroups.flatMap { it.second }) assertTrue(s, SportsData.leagueLabel(s, s) != s)
    }
}
