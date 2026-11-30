@file:Suppress("LoggingSimilarMessage")

package no.kartverket.nibas.nibasarbeidsliste.matrikkelEndringslogg

import no.kartverket.nibas.matrikkel.api.domain.MatrikkelContext
import no.kartverket.nibas.matrikkel.api.domain.geometri.Arc
import no.kartverket.nibas.matrikkel.api.domain.geometri.Polyline
import no.kartverket.nibas.matrikkel.api.domain.kommune.Kommune
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.Matrikkelenhet
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.MatrikkelenhetIdList
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.Teiggrense
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.TeiggrenseId
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.Teiggrensepunkt
import no.kartverket.nibas.matrikkel.api.domain.matrikkelenhet.TeiggrensepunktId
import no.kartverket.nibas.matrikkel.api.service.matrikkelenhet.MatrikkelenhetService
import no.kartverket.nibas.matrikkel.api.service.store.StoreService
import no.kartvkerket.nibas.arbeidsliste.matrikkel.changelog.BubbleWrapper
import no.kartvkerket.nibas.arbeidsliste.matrikkel.changelog.ChangeSet
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Date
import java.sql.Timestamp

/**
 * Converts ChangeSet objects from MatrikkelChangelog to raw database tables.
 */
@Service
class ChangeSetProcessor(
    private val jdbcTemplate: JdbcTemplate,
    private val matrikkelenhetService: MatrikkelenhetService,
    private val storeService: StoreService
) {
    companion object {
        private val log = LoggerFactory.getLogger(ChangeSetProcessor::class.java)
    }


    @Transactional
    fun processChangeSet(
        changeSet: ChangeSet,
        matrikkelContext: MatrikkelContext,
        kommuneMap: Map<Int, Kommune>
    ): Int {
        var processedCount = 0

        changeSet.deletedBoundaryLineIds.forEach { id ->
            deleteTeiggrense(id.value, "deleted or no longer administrative")
        }
        changeSet.deletedBoundaryPointIds.forEach { id ->
            deleteTeiggrensepunkt(id.value, "deleted")
        }

        changeSet.changedBoundaryPoints.forEach { (_, wrapper) ->
            processGrensepunkt(wrapper, matrikkelContext, kommuneMap)
        }

        changeSet.changedBoundaryLines.forEach { wrapper ->
            processGrenselinje(wrapper, matrikkelContext, kommuneMap)
            processedCount++
        }

        return processedCount
    }

    private fun processGrensepunkt(
        wrapper: BubbleWrapper<Teiggrensepunkt>,
        matrikkelContext: MatrikkelContext,
        kommuneMap: Map<Int, Kommune>
    ) {
        val punkt = wrapper.bubble

        if (punkt.sluttdato?.timestamp != null) {
            deleteTeiggrensepunkt(punkt.id?.value!!, "sluttdato=${punkt.sluttdato?.timestamp}")
            return
        }

        val punktKommune = lookupKommuneForPoint(punkt.id?.value!!, matrikkelContext, kommuneMap)

        try {
            val existing = jdbcTemplate.queryForMap(
                """SELECT positionx, positiony, koordinatsystemkodeid, grensemerkenedsattiid,
                   grensepunkttypeid, malemetodeid, noyaktighet, datafangstdato, kommunenrstrengcache,
                   oppdateringsdato, oppdatertav, versjonid, uuid FROM nibas_arbeidsliste_schema.raw_matrikkel_grensepunkt WHERE id = ?""",
                punkt.id?.value
            )
            logChanges("Teiggrensepunkt", punkt.id?.value, existing, listOf(
                "positionx" to punkt.posisjon?.x,
                "positiony" to punkt.posisjon?.y,
                "koordinatsystemkodeid" to punkt.koordinatsystemKodeId?.value,
                "grensemerkenedsattiid" to punkt.grensemerkeNedsattIId?.value,
                "grensepunkttypeid" to punkt.grensepunkttypeId?.value,
                "malemetodeid" to punkt.kvalitet?.malemetodeId?.value,
                "noyaktighet" to punkt.kvalitet?.noyaktighet,
                "kommunenrstrengcache" to punktKommune,
            ))
        } catch (_: Exception) {
            log.info("New Teiggrensepunkt id={}", punkt.id?.value)
        }

        jdbcTemplate.update(
            """
            INSERT INTO nibas_arbeidsliste_schema.raw_matrikkel_grensepunkt (
                id, positionx, positiony, koordinatsystemkodeid,
                grensemerkenedsattiid, grensepunkttypeid, malemetodeid,
                noyaktighet, datafangstdato, grensepunktnr, kommunenrstrengcache,
                versjon, oppdateringsdato, oppdatertav, versjonid, uuid
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                positionx = EXCLUDED.positionx,
                positiony = EXCLUDED.positiony,
                koordinatsystemkodeid = EXCLUDED.koordinatsystemkodeid,
                grensemerkenedsattiid = EXCLUDED.grensemerkenedsattiid,
                grensepunkttypeid = EXCLUDED.grensepunkttypeid,
                malemetodeid = EXCLUDED.malemetodeid,
                noyaktighet = EXCLUDED.noyaktighet,
                datafangstdato = EXCLUDED.datafangstdato,
                grensepunktnr = EXCLUDED.grensepunktnr,
                kommunenrstrengcache = EXCLUDED.kommunenrstrengcache,
                versjon = EXCLUDED.versjon,
                oppdateringsdato = EXCLUDED.oppdateringsdato,
                oppdatertav = EXCLUDED.oppdatertav,
                versjonid = EXCLUDED.versjonid,
                uuid = EXCLUDED.uuid
            """,
            punkt.id?.value,                                                    // id
            punkt.posisjon?.x,                                               // positionx
            punkt.posisjon?.y,                                               // positiony
            punkt.koordinatsystemKodeId?.value,                              // koordinatsystemkodeid
            punkt.grensemerkeNedsattIId?.value,                              // grensemerkenedsattiid
            punkt.grensepunkttypeId?.value,                                  // grensepunkttypeid
            punkt.kvalitet?.malemetodeId?.value,                             // malemetodeid
            punkt.kvalitet?.noyaktighet,                                     // noyaktighet
            punkt.datafangstdato?.date?.toGregorianCalendar()?.time?.let {
                Date(it.time)
            },   // datafangstdato
            null,                                                            // grensepunktnr - Oracle only
            punktKommune,                                                    // kommunenrstrengcache
            null,                                                            // versjon - Oracle only
            punkt.oppdateringsdato?.timestamp?.toGregorianCalendar()?.time?.let {
                Timestamp(it.time)
            },  // oppdateringsdato
            punkt.oppdatertAv,                                               // oppdatertav
            punkt.versjonId,                                                 // versjonid
            punkt.uuid?.uuid                                                 // uuid
        )
    }

    private fun processGrenselinje(
        wrapper: BubbleWrapper<Teiggrense>,
        matrikkelContext: MatrikkelContext,
        kommuneMap: Map<Int, Kommune>
    ) {
        val grense = wrapper.bubble

        if (grense.sluttdato?.timestamp != null || grense.administrativGrenseKodeId.value <= 0L) {
            deleteTeiggrense(grense.id?.value!!,
                "sluttdato=${grense.sluttdato?.timestamp}, administrativGrenseKodeId=${grense.administrativGrenseKodeId.value}")
            return
        }

        val kurvepositions = when (val kurve = grense.kurve) {
            is Polyline -> {
                val positions = kurve.kurvepunkter?.item ?: emptyList()
                if (positions.isNotEmpty()) {
                    val coordsList = positions.map { pos -> "[${pos.x},${pos.y}]" }
                    "[${coordsList.joinToString(",")}]"
                } else null
            }

            is Arc -> {
                val buepunkt = kurve.buepunkt
                if (buepunkt != null) {
                    "[[${buepunkt.x},${buepunkt.y}]]"
                } else null
            }

            else -> null
        }

        val grenseKommune = lookupKommuneForLine(grense.id?.value!!, matrikkelContext, kommuneMap)

        try {
            val existing = jdbcTemplate.queryForMap(
                """SELECT hjelpelinjetypeid, omtvistet, folgerterrengdetaljid, administrativgrensekodeid,
                   malemetodeid, noyaktighet, datafangstdato, lagretnoyaktighetsklasse, kommunenrstrengcache, kurvesegmenttype,
                   kurvekoordinatsystemkode, kurvestartpunktid, kurveendpunktid, kurvebuepunktx, kurvebuepunkty,
                   kurvepositions, oppdateringsdato, oppdatertav, versjonid FROM nibas_arbeidsliste_schema.raw_matrikkel_grenselinje WHERE id = ?""",
                grense.id?.value
            )
            val changes = changedFields(existing, listOf(
                "hjelpelinjetypeid" to grense.hjelpelinjetypeId?.value,
                "omtvistet" to grense.isOmtvistet,
                "folgerterrengdetaljid" to grense.folgerTerrengdetaljId?.value,
                "administrativgrensekodeid" to grense.administrativGrenseKodeId?.value,
                "malemetodeid" to grense.kvalitet?.malemetodeId?.value,
                "noyaktighet" to grense.kvalitet?.noyaktighet,
                "kommunenrstrengcache" to grenseKommune,
                "kurvestartpunktid" to grense.kurve?.startpunktId?.value,
                "kurveendpunktid" to grense.kurve?.endpunktId?.value,
            ))
            // Coordinates can be very long, so only say that the geometry changed.
            if (normalizeValue(existing["kurvepositions"]) != kurvepositions) changes += "geometry changed"
            logChanges("Teiggrense", grense.id?.value, changes)
        } catch (_: Exception) {
            log.info("New Teiggrense id={}", grense.id?.value)
        }

        jdbcTemplate.update(
            """
            INSERT INTO nibas_arbeidsliste_schema.raw_matrikkel_grenselinje (
                id, hjelpelinjetypeid, omtvistet, folgerterrengdetaljid,
                administrativgrensekodeid, malemetodeid, noyaktighet, datafangstdato,
                informasjon, lagretnoyaktighetsklasse, kommunenrstrengcache, versjon,
                kurvesegmenttype, kurvekoordinatsystemkode, kurvestartpunktid, kurveendpunktid,
                kurvebuepunktx, kurvebuepunkty, kurvepositions, oppdateringsdato,
                oppdatertav, versjonid
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                hjelpelinjetypeid = EXCLUDED.hjelpelinjetypeid,
                omtvistet = EXCLUDED.omtvistet,
                folgerterrengdetaljid = EXCLUDED.folgerterrengdetaljid,
                administrativgrensekodeid = EXCLUDED.administrativgrensekodeid,
                malemetodeid = EXCLUDED.malemetodeid,
                noyaktighet = EXCLUDED.noyaktighet,
                datafangstdato = EXCLUDED.datafangstdato,
                informasjon = EXCLUDED.informasjon,
                lagretnoyaktighetsklasse = EXCLUDED.lagretnoyaktighetsklasse,
                kommunenrstrengcache = EXCLUDED.kommunenrstrengcache,
                versjon = EXCLUDED.versjon,
                kurvesegmenttype = EXCLUDED.kurvesegmenttype,
                kurvekoordinatsystemkode = EXCLUDED.kurvekoordinatsystemkode,
                kurvestartpunktid = EXCLUDED.kurvestartpunktid,
                kurveendpunktid = EXCLUDED.kurveendpunktid,
                kurvebuepunktx = EXCLUDED.kurvebuepunktx,
                kurvebuepunkty = EXCLUDED.kurvebuepunkty,
                kurvepositions = EXCLUDED.kurvepositions,
                oppdateringsdato = EXCLUDED.oppdateringsdato,
                oppdatertav = EXCLUDED.oppdatertav,
                versjonid = EXCLUDED.versjonid
            """,
            grense.id?.value,                                                   // id
            grense.hjelpelinjetypeId?.value,                                     // hjelpelinjetypeid
            grense.isOmtvistet,                                                  // omtvistet
            grense.folgerTerrengdetaljId?.value,                                 // folgerterrengdetaljid
            grense.administrativGrenseKodeId?.value,                             // administrativgrensekodeid
            grense.kvalitet?.malemetodeId?.value,                                // malemetodeid
            grense.kvalitet?.noyaktighet,                                        // noyaktighet
            grense.datafangstdato?.date?.toGregorianCalendar()?.time?.let {
                Date(it.time)
            },     // datafangstdato
            null,                                                                // informasjon
            grense.lagretNoyaktighetsklasseId?.value,                            // lagretnoyaktighetsklasse
            grenseKommune,                                                       // kommunenrstrengcache
            null,                                                                // versjon
            when (grense.kurve) {                                                // kurvesegmenttype
                is Polyline -> "polyline"
                is Arc -> "arc"
                else -> "unknown"
            },
            grense.kurve?.koordinatsystemKodeId?.value,                          // kurvekoordinatsystemkode
            grense.kurve?.startpunktId?.value,                                   // kurvestartpunktid
            grense.kurve?.endpunktId?.value,                                     // kurveendpunktid
            if (grense.kurve is Arc) (grense.kurve as Arc).buepunkt?.x else null, // kurvebuepunktx
            if (grense.kurve is Arc) (grense.kurve as Arc).buepunkt?.y else null, // kurvebuepunkty
            kurvepositions,                                                      // kurvepositions
            grense.oppdateringsdato?.timestamp?.toGregorianCalendar()?.time?.let {
                Timestamp(it.time)
            },     // oppdateringsdato
            grense.oppdatertAv,                                                  // oppdatertav
            grense.versjonId                                                     // versjonid
        )
    }


    private fun deleteTeiggrensepunkt(id: Long, reason: String) {
        val rowsDeleted = jdbcTemplate.update(
            "DELETE FROM nibas_arbeidsliste_schema.raw_matrikkel_grensepunkt WHERE id = ?",
            id
        )
        log.info("Deleted Teiggrensepunkt id={} ({}), rows={}", id, reason, rowsDeleted)
    }


    private fun deleteTeiggrense(id: Long, reason: String) {
        val rowsDeleted = jdbcTemplate.update(
            "DELETE FROM nibas_arbeidsliste_schema.raw_matrikkel_grenselinje WHERE id = ?",
            id
        )
        log.info("Deleted Teiggrense id={} ({}), rows={}", id, reason, rowsDeleted)
    }

    private fun changedFields(existing: Map<String, Any?>, newValues: List<Pair<String, Any?>>): MutableList<String> =
        newValues.mapNotNullTo(mutableListOf()) { (field, newValue) ->
            val old = normalizeValue(existing[field])
            val new = normalizeValue(newValue)
            if (old != new) "$field: $old -> $new" else null
        }

    private fun logChanges(type: String, id: Long?, existing: Map<String, Any?>, newValues: List<Pair<String, Any?>>) =
        logChanges(type, id, changedFields(existing, newValues))

    private fun logChanges(type: String, id: Long?, changes: List<String>) {
        if (changes.isNotEmpty()) {
            log.info("Updated {} id={}: {}", type, id, changes.joinToString(", "))
        }
    }

    private fun normalizeValue(value: Any?): Any? {
        return when (value) {
            is Number -> value.toLong()
            else -> value
        }
    }

    private fun lookupKommuneForPoint(
        pointId: Long,
        matrikkelContext: MatrikkelContext,
        kommuneMap: Map<Int, Kommune>
    ): String? {
        return try {
            val matrikkelenheterIds = matrikkelenhetService.findMatrikkelenheterForTeiggrensepunkt(
                TeiggrensepunktId(pointId),
                matrikkelContext
            )
            getKommuneNumberFromMatrikkelenhet(matrikkelenheterIds, matrikkelContext, kommuneMap)
        } catch (e: Exception) {
            log.warn("Failed to lookup kommune for point {}: {}", pointId, e.message)
            null
        }
    }

    private fun lookupKommuneForLine(
        lineId: Long,
        matrikkelContext: MatrikkelContext,
        kommuneMap: Map<Int, Kommune>
    ): String? {
        return try {
            val matrikkelenheterIds = matrikkelenhetService.findMatrikkelenheterForTeiggrense(
                TeiggrenseId(lineId),
                matrikkelContext
            )
            getKommuneNumberFromMatrikkelenhet(matrikkelenheterIds, matrikkelContext, kommuneMap)

        } catch (e: Exception) {
            log.warn("Failed to lookup kommune for line {}: {}", lineId, e.message)
            null
        }
    }

    private fun getKommuneNumberFromMatrikkelenhet(matrikkelenheterIds: MatrikkelenhetIdList?,
                                                   matrikkelContext: MatrikkelContext,
                                                   kommuneMap: Map<Int, Kommune>): String? {

        val kommuneNumbers = mutableSetOf<String>()
        matrikkelenheterIds?.item?.forEach { matrikkelenhetId ->
            try {

                val matrikkelenhetObject = storeService.getObject(matrikkelenhetId, matrikkelContext)
                if (matrikkelenhetObject is Matrikkelenhet) {
                    val kommuneId = matrikkelenhetObject.matrikkelnummer?.kommuneId
                    kommuneId?.let {
                        val kommune = kommuneMap[it.value.toInt()]
                        kommune?.kommunenummer?.let { number -> kommuneNumbers.add(number) }
                    }
                }
            } catch (e: Exception) {
                log.warn("Failed to process matrikkelenhet {}: {}", matrikkelenhetId, e.message ?: "")
            }
        }
        return if (kommuneNumbers.isNotEmpty()) kommuneNumbers.sorted().joinToString(",") else null

    }

}
