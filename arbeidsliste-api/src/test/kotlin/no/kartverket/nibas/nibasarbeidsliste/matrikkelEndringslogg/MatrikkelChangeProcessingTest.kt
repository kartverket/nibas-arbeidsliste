package no.kartverket.nibas.nibasarbeidsliste.matrikkelEndringslogg

import no.kartverket.nibas.matrikkel.api.domain.MatrikkelBubbleIdList
import no.kartverket.nibas.matrikkel.api.domain.MatrikkelBubbleObject
import no.kartverket.nibas.matrikkel.api.domain.MatrikkelBubbleObjectList
import no.kartverket.nibas.matrikkel.api.domain.MatrikkelContext
import no.kartverket.nibas.matrikkel.api.domain.Timestamp
import no.kartverket.nibas.matrikkel.api.domain.endringslogg.Endringer
import no.kartverket.nibas.matrikkel.api.domain.endringslogg.Endringstype
import no.kartverket.nibas.matrikkel.api.domain.endringslogg.MatrikkelEndring
import no.kartverket.nibas.matrikkel.api.domain.endringslogg.MatrikkelEndringId
import no.kartverket.nibas.matrikkel.api.domain.endringslogg.MatrikkelEndringList
import no.kartverket.nibas.matrikkel.api.domain.geometri.Polyline
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.MatrikkelenhetIdList
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.Teiggrense
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.TeiggrenseId
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.TeiggrensepunktId
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.koder.AdministrativGrenseKodeId
import no.kartverket.nibas.matrikkel.api.exception.ObjectsNotFoundFaultInfo
import no.kartverket.nibas.matrikkel.api.service.endringslogg.EndringsloggService
import no.kartverket.nibas.matrikkel.api.service.matrikkelenhet.MatrikkelenhetService
import no.kartverket.nibas.matrikkel.api.service.store.ServiceException
import no.kartverket.nibas.matrikkel.api.service.store.StoreService
import no.kartvkerket.nibas.arbeidsliste.matrikkel.changelog.BubbleWrapper
import no.kartvkerket.nibas.arbeidsliste.matrikkel.changelog.ChangeSet
import no.kartvkerket.nibas.arbeidsliste.matrikkel.changelog.MatrikkelChangeLog
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.JdbcTemplate
import javax.xml.datatype.DatatypeFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MatrikkelChangeProcessingTest {
    private val context = MatrikkelContext()
    private val jdbc = RecordingJdbcTemplate()
    private val matrikkelenhetService = mock(MatrikkelenhetService::class.java) { invocation ->
        check(invocation.method.name == "findMatrikkelenheterForTeiggrense")
        MatrikkelenhetIdList(emptyList())
    }
    private val processor = ChangeSetProcessor(jdbc, matrikkelenhetService, mock(StoreService::class.java))

    @Test
    fun `remove an existing line when it stops being administrative`() {
        jdbc.rawLines[1L] = 1L

        val changes = readChanges(listOf(event(1, Endringstype.OPPDATERING)), listOf(line(1, 0)))
        process(changes)

        assertEquals(setOf(TeiggrenseId(1)), changes.single().deletedBoundaryLineIds)
        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
        assertTrue(jdbc.upsertedLineIds.isEmpty())
    }

    @Test
    fun `replacement leaves only the current line across changelog pages and retries`() {
        jdbc.rawLines[1L] = 1L
        val events = listOf(event(1, Endringstype.OPPDATERING), event(2, Endringstype.NYOPPRETTING))
        val objects = listOf(line(1, 0), line(2, 1))

        repeat(2) {
            process(readChanges(events, objects, pageSize = 1))

            assertEquals(mapOf(2L to 1L), jdbc.rawLines)
        }
        assertEquals(listOf(1L, 1L), jdbc.deletedLineIds)
        assertEquals(listOf(2L, 2L), jdbc.upsertedLineIds)
    }

    @Test
    fun `remove a non-administrative line even when it also has sluttdato`() {
        jdbc.rawLines[1L] = 1L

        process(readChanges(listOf(event(1, Endringstype.OPPDATERING)), listOf(line(1, 0, ended = true))))

        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
    }

    @Test
    fun `group removal by the fetched state timestamp just like other state changes`() {
        jdbc.rawLines[1L] = 1L
        val changes = readChanges(
            listOf(event(1, Endringstype.OPPDATERING), event(2, Endringstype.NYOPPRETTING, second = 2)),
            listOf(line(1, 0, second = 3), line(2, 1, second = 2))
        )

        process(changes)

        val expectedInstants = listOf(2, 3).map { timestamp(it).timestamp.toGregorianCalendar().toInstant() }
        assertEquals(expectedInstants, changes.map { it.instant })
        assertEquals(setOf(TeiggrenseId(1)), changes.last().deletedBoundaryLineIds)
        assertEquals(mapOf(2L to 1L), jdbc.rawLines)
    }

    @Test
    fun `keep updates between administrative codes`() {
        jdbc.rawLines[1L] = 1L

        process(readChanges(listOf(event(1, Endringstype.OPPDATERING)), listOf(line(1, 2))))

        assertEquals(mapOf(1L to 2L), jdbc.rawLines)
        assertTrue(jdbc.deletedLineIds.isEmpty())
        assertEquals(listOf(1L), jdbc.upsertedLineIds)
    }

    @Test
    fun `process an explicit deletion without an available object`() {
        jdbc.rawLines[1L] = 1L

        process(readChanges(listOf(event(1, Endringstype.SLETTING)), emptyList()))

        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
    }

    @Test
    fun `preserve a deletion-only final page after a failed object fetch`() {
        jdbc.rawLines[1L] = 1L
        val changes = readChanges(
            listOf(event(1, Endringstype.OPPDATERING), event(1, Endringstype.SLETTING, second = 2)),
            emptyList(),
            pageSize = 1
        )

        process(changes)

        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
    }

    @Test
    fun `remove an ended administrative line`() {
        jdbc.rawLines[1L] = 1L

        process(readChanges(listOf(event(1, Endringstype.OPPDATERING)), listOf(line(1, 1, ended = true))))

        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
    }

    @Test
    fun `processor never stores a non-administrative line even if received directly`() {
        jdbc.rawLines[1L] = 1L
        val change = ChangeSet(
            timestamp(1).timestamp.toGregorianCalendar().toInstant(),
            setOf(BubbleWrapper(line(1, 0))),
            emptyMap(),
            emptySet()
        )

        process(listOf(change))

        assertTrue(jdbc.rawLines.isEmpty())
        assertEquals(listOf(1L), jdbc.deletedLineIds)
        assertTrue(jdbc.upsertedLineIds.isEmpty())
    }

    @Test
    fun `a new non-administrative line does not enter the local dataset`() {
        process(readChanges(listOf(event(1, Endringstype.NYOPPRETTING)), listOf(line(1, 0))))

        assertTrue(jdbc.rawLines.isEmpty())
        assertTrue(jdbc.upsertedLineIds.isEmpty())
    }

    private fun process(changes: List<ChangeSet>) {
        changes.forEach { processor.processChangeSet(it, context, emptyMap()) }
    }

    private fun readChanges(
        events: List<MatrikkelEndring>,
        objects: List<MatrikkelBubbleObject>,
        pageSize: Int = events.size
    ): List<ChangeSet> {
        val pages = events.chunked(pageSize)
        var nextPage = 0
        val changelog = mock(EndringsloggService::class.java) { invocation ->
            check(invocation.method.name == "findEndringer")
            val page = pages[nextPage++]
            Endringer(MatrikkelEndringList(page), nextPage == pages.size, MatrikkelEndringId(nextPage.toLong()), null)
        }
        val store = mock(StoreService::class.java) { invocation ->
            check(invocation.method.name == "getObjects")
            val ids = (invocation.arguments[0] as MatrikkelBubbleIdList).item
            val missing = ids.filter { id -> objects.none { it.id == id } }
            if (missing.isNotEmpty()) {
                throw ServiceException("Not found", ObjectsNotFoundFaultInfo().apply { idsNotFound = MatrikkelBubbleIdList(missing) })
            }
            MatrikkelBubbleObjectList(objects.filter { it.id in ids })
        }
        return MatrikkelChangeLog(changelog, store, context, pageSize)
            .findAdminBorderChanges(MatrikkelEndringId(0)).asSequence().toList()
    }

    private fun event(id: Long, type: Endringstype, second: Int = 1) = MatrikkelEndring().apply {
        endretBubbleId = TeiggrenseId(id)
        endringstype = type
        endringstidspunkt = timestamp(second)
    }

    private fun line(id: Long, code: Long, ended: Boolean = false, second: Int = 1) = Teiggrense().apply {
        this.id = TeiggrenseId(id)
        administrativGrenseKodeId = AdministrativGrenseKodeId(code)
        oppdateringsdato = timestamp(second)
        if (ended) sluttdato = timestamp(second)
        kurve = Polyline().apply {
            startpunktId = TeiggrensepunktId(10)
            endpunktId = TeiggrensepunktId(11)
        }
    }

    private fun timestamp(second: Int) = Timestamp(
        DatatypeFactory.newInstance().newXMLGregorianCalendar("2026-01-01T00:00:${second.toString().padStart(2, '0')}Z")
    )

    // Exercise the real reader and processor without a database; retain the rows their JDBC writes would affect.
    private class RecordingJdbcTemplate : JdbcTemplate() {
        val rawLines = linkedMapOf<Long, Long>()
        val deletedLineIds = mutableListOf<Long>()
        val upsertedLineIds = mutableListOf<Long>()

        override fun queryForMap(sql: String, vararg args: Any?): MutableMap<String, Any> = linkedMapOf()

        override fun update(sql: String, vararg args: Any?): Int {
            val normalized = sql.trim().replace(Regex("\\s+"), " ")
            val id = args[0] as Long
            return when {
                normalized.startsWith("DELETE FROM nibas_arbeidsliste_schema.raw_matrikkel_grenselinje") -> {
                    deletedLineIds.add(id)
                    if (rawLines.remove(id) != null) 1 else 0
                }
                normalized.startsWith("INSERT INTO nibas_arbeidsliste_schema.raw_matrikkel_grenselinje") -> {
                    upsertedLineIds.add(id)
                    rawLines[id] = args[4] as Long
                    1
                }
                else -> error("Unexpected JDBC write: $normalized")
            }
        }
    }
}
