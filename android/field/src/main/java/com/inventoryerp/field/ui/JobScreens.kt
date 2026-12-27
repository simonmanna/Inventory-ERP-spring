package com.inventoryerp.field.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inventoryerp.field.R
import com.inventoryerp.field.data.Group
import com.inventoryerp.field.data.Job
import com.inventoryerp.field.data.JobRow
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.untilClosed
import com.inventoryerp.field.data.PhoneState
import com.inventoryerp.field.data.PhotoRow
import com.inventoryerp.field.data.matching
import com.inventoryerp.field.data.Problem
import com.inventoryerp.field.data.Row as Size
import com.inventoryerp.field.data.newId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode

fun two(v: BigDecimal): String = v.setScale(2, RoundingMode.HALF_UP).toPlainString()

/** Customer, site and stone: of a new job ([row] null), or of one already here. */
@Composable
fun HeaderScreen(actions: Actions, row: JobRow?, phone: PhoneState, back: () -> Unit, saved: (String) -> Unit) {
    val was = row?.job ?: Job()
    // The office links the customer of a job it knows; until then the operator may choose or write one
    val fixed = was.linkedCustomer != null && row?.revision != null
    var customer by rememberSaveable { mutableStateOf(was.customer) }
    var linked by rememberSaveable { mutableStateOf(was.linkedCustomer) }
    var partner by rememberSaveable { mutableStateOf(was.partnerId) }
    var number by rememberSaveable { mutableStateOf(was.phone) }
    var site by rememberSaveable { mutableStateOf(was.site) }
    var stone by rememberSaveable { mutableStateOf(was.stone) }
    var stoneId by rememberSaveable { mutableStateOf(was.stoneId) }
    var ownStone by rememberSaveable { mutableStateOf(was.stone.isNotBlank() && was.stoneId == null) }
    var thickness by rememberSaveable { mutableStateOf(was.thickness) }
    var notes by rememberSaveable { mutableStateOf(was.notes) }
    var seller by rememberSaveable { mutableStateOf(was.salespersonId) }
    val nobody = stringResource(R.string.nobody)
    val other = stringResource(R.string.other)
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(if (row == null) R.string.new_job else R.string.job_details), back)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
            if (fixed) Text(was.linkedCustomer.orEmpty(), style = MaterialTheme.typography.titleMedium)
            else {
                if (linked != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(linked!!, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ linked = null; partner = null }) { Text(stringResource(R.string.change)) }
                } else Field(stringResource(R.string.customer_name), customer) { customer = it.take(160) }
                val known = if (linked != null || row?.revision != null) emptyList()
                else (phone.customers.matching(customer) + phone.customers.matching(number)).distinct().take(4)
                if (known.isNotEmpty()) {
                    Text(stringResource(R.string.known_customers), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    known.forEach { c ->
                        OutlinedButton(
                            { linked = c.name; partner = c.id; customer = ""; c.phone?.let { number = it.take(40) } },
                            Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) { Text(listOfNotNull(c.name, c.phone).joinToString(" · "), Modifier.fillMaxWidth()) }
                    }
                }
                Field(stringResource(R.string.customer_phone), number) { number = it.take(40) }
            }
            if (was.siteName != null) Text(was.siteName) else Field(stringResource(R.string.site), site) { site = it.take(300) }
            if (phone.stones.isNotEmpty()) Picker(
                stringResource(R.string.stone), if (ownStone) other else stone.ifBlank { nobody },
                listOf(null to nobody) + phone.stones.map { it.id to it.name } + (null to other),
            ) { i ->
                ownStone = i > phone.stones.size
                val picked = phone.stones.getOrNull(i - 1)
                stoneId = picked?.id
                stone = picked?.name?.take(160).orEmpty()
            }
            if (ownStone || phone.stones.isEmpty()) Field(stringResource(if (phone.stones.isEmpty()) R.string.stone else R.string.stone_other), stone) {
                stone = it.take(160)
                stoneId = null
            }
            Text(stringResource(R.string.thickness), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("20" to "20 mm", "30" to "30 mm", Job.UNSURE to stringResource(R.string.not_sure)).forEach { (v, words) ->
                    FilterChip(thickness == v, { thickness = v }, { Text(words) }, Modifier.heightIn(min = 48.dp))
                }
            }
            Field(stringResource(R.string.notes), notes, lines = 3) { notes = it.take(2000) }
            val salespeople = phone.salespeople
            if (row?.revision == null && salespeople.isNotEmpty()) Picker(
                stringResource(R.string.salesperson), salespeople.find { it.id == seller }?.name ?: nobody,
                listOf(null to nobody) + salespeople.map { it.id to it.name },
            ) { i -> seller = salespeople.getOrNull(i - 1)?.id }
        }
        Column(Modifier.padding(16.dp)) {
            BigButton(stringResource(R.string.save), customer.isNotBlank() || linked != null) {
                val to: (Job) -> Job = { 
                    it.copy(
                        customer = customer, phone = number, site = site, stone = stone, stoneId = stoneId, thickness = thickness, notes = notes,
                        salespersonId = seller, linkedCustomer = linked, partnerId = partner,
                    )
                }
                var id = row?.id
                actions.act({ saved(id!!) }) { if (id == null) id = jobs.create(to(Job())) else jobs.edit(id!!, to) }
            }
        }
    }
}

/** One job: its groups, photos, what is still open, and sending. [go] null: back to the list. */
@Composable
fun JobScreen(actions: Actions, id: String, phone: PhoneState, go: (String?) -> Unit) {
    val all by remember { actions.shop.dao.jobs().untilClosed() }.collectAsStateWithLifecycle(null)
    val photos by remember { actions.shop.dao.photos().untilClosed() }.collectAsStateWithLifecycle(emptyList())
    var part by rememberSaveable(id) { mutableStateOf("") }
    val row = (all ?: return).find { it.id == id }
    if (row == null) {
        TopBar(stringResource(R.string.job_gone), { go(null) })
        return
    }
    val job = row.job
    val group = job.groups.find { part == "measure/${it.id}" || part == "skirting/${it.id}" }
    val home = { part = "" }
    if (part.isNotEmpty()) BackHandler(onBack = home)
    when {
        part == "header" && row.open -> HeaderScreen(actions, row, phone, home) { part = "" }
        part == "photo" && row.open -> CameraScreen(home) { jpeg -> actions.act { jobs.addPhoto(id, jpeg) } }
        part.startsWith("measure/") && group != null && row.open -> MeasureScreen(actions, row, group, home) { part = "skirting/${group.id}" }
        part.startsWith("skirting/") && group != null && row.open -> SkirtingScreen(actions, row, group, home) { part = "measure/$it" }
        else -> Overview(actions, row, photos.filter { it.jobId == id }, { part = it }, go)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Overview(actions: Actions, row: JobRow, photos: List<PhotoRow>, open: (String) -> Unit, go: (String?) -> Unit) {
    val context = LocalContext.current
    val job = row.job
    val id = row.id
    val t = Measure.totals(job.unit, job.groups)
    val missing = job.missing()
    var ask by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val toGroups = remember { BringIntoViewRequester() }
    val toCounts = remember { BringIntoViewRequester() }
    val toChecks = remember { BringIntoViewRequester() }
    var dropPhoto by remember { mutableStateOf<PhotoRow?>(null) }
    Column(Modifier.fillMaxSize()) {
        TopBar(job.title.ifBlank { stringResource(R.string.no_name) }, { go(null) }) {
            if (row.open) TextButton({ open("header") }) { Text(stringResource(R.string.edit)) }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
            Text(listOfNotNull(row.number, stateText(row), job.plannedDate).joinToString(" · "), color = MaterialTheme.colorScheme.primary)
            if (row.conflict) {
                val mine = stringResource(if (row.problem == Problem.NOT_YOURS) R.string.conflict_gone else R.string.conflict_changed)
                Note(mine, Tone.STOP) {
                    TextButton({ ask = "mine" }) { Text(stringResource(R.string.keep_as_new)) }
                    TextButton({ ask = "office" }) { Text(stringResource(R.string.use_office)) }
                }
            } else row.problem?.let { Note(if (it == Problem.NOT_ALLOWED) stringResource(R.string.not_allowed) else it, Tone.STOP) }
            if (job.question != null) Question(actions, row, photos.any { !it.sent })
            job.instructions?.let { Note(it, Tone.INFO) }
            Details(job)

            job.groups.forEach { g ->
                val gt = Measure.totals(job.unit, listOf(g))
                Card(
                    { open("measure/${g.id}") }, Modifier.fillMaxWidth(), enabled = row.open, shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        MaterialTheme.colorScheme.surface, disabledContainerColor = MaterialTheme.colorScheme.surface,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                            Text(g.name, style = MaterialTheme.typography.titleMedium)
                            Text(totalsText(gt))
                            Text(stringResource(R.string.running_metres, two(gt.run)), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!row.open) g.rows.forEach { Text(sizeText(it)) }
                        }
                        // Beside the figures: below them it would push "Add a group" off the screen
                        if (row.open && Measure.offersSkirting(g, job.groups)) OutlinedButton(
                            { open("skirting/${g.id}") }, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp),
                        ) { Text("+ " + stringResource(R.string.add_skirting)) }
                    }
                }
            }
            if (row.open) Column(Modifier.bringIntoViewRequester(toGroups)) { GroupAdder(job.groups.map { it.name }) { name ->
                val g = Group(newId(), name)
                actions.act({ open("measure/${g.id}") }) { jobs.edit(id) { it.copy(groups = it.groups + g) } }
            } }

            Text(stringResource(R.string.photos, photos.size), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                photos.filter { !it.sent }.forEach { p ->
                    Thumb(actions, p) { if (row.open) dropPhoto = p }
                }
            }
            if (row.open) OutlinedButton({ open("photo") }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.take_photo)) }

            if (row.open) Questions(actions, row, toCounts, toChecks)
            if (t.rows > 0) OutlinedButton(
                {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, job.asText())
                    context.startActivity(Intent.createChooser(send, null))
                }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text(stringResource(R.string.share_text)) }
            if (row.open && row.revision == null) TextButton({ ask = "delete" }) { Text(stringResource(R.string.delete_job), color = MaterialTheme.colorScheme.error) }
        }
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
            if (t.rows > 0) Text(totalsText(t), style = MaterialTheme.typography.titleMedium)
            when {
                row.open -> {
                    // Each of these leads to where it is put right
                    missing.forEach { code ->
                        Surface(
                            {
                                when (code) {
                                    Job.NO_CUSTOMER, Job.NO_THICKNESS -> open("header")
                                    Job.GUESSED -> scope.launch { toCounts.bringIntoView() }
                                    Job.UNCHECKED -> scope.launch { toChecks.bringIntoView() }
                                    else -> job.groups.find { it.rows.isEmpty() }?.let { open("measure/${it.id}") } ?: scope.launch { toGroups.bringIntoView() }
                                }
                            },
                            Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer,
                        ) {
                            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(missingText(code), Modifier.weight(1f))
                                Icon(painterResource(R.drawable.ic_go), null)
                            }
                        }
                    }
                    BigButton(stringResource(R.string.send), missing.isEmpty()) { actions.act({ actions.send(); go(null) }) { jobs.send(id) } }
                }
                row.status == "submitted" && !row.conflict && row.pending == null ->
                    if (ask == "correct") Correct({ why -> actions.act({ ask = "" }) { try { sync.correct(id, why) } finally { actions.send() } } }) { ask = "" }
                    else OutlinedButton({ ask = "correct" }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(stringResource(R.string.correct)) }
                row.send && row.pending == null -> OutlinedButton({ actions.act { jobs.takeBack(id) } }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.take_back))
                }
            }
        }
    }
    when (ask) {
        "mine" -> {
            val remark = stringResource(R.string.replaces)
            Ask(stringResource(R.string.keep_as_new), stringResource(R.string.keep_as_new_ask), stringResource(R.string.keep_as_new), onYes = {
                var fresh: String? = null
                actions.act({ actions.send(); go(fresh) }) { fresh = jobs.keepAsNew(id) { number -> remark.format(number) } }
            }) { ask = "" }
        }
        "office" -> Ask(stringResource(R.string.use_office), stringResource(R.string.use_office_ask), stringResource(R.string.use_office), true, {
            actions.act({ actions.send(); go(null) }) { jobs.useOffice(id) }
        }) { ask = "" }
        "delete" -> Ask(stringResource(R.string.delete_job), stringResource(R.string.delete_job_ask), stringResource(R.string.delete), true, {
            actions.act({ go(null) }) { jobs.delete(id) }
        }) { ask = "" }
    }
    dropPhoto?.let { p ->
        Ask(stringResource(R.string.delete_photo), stringResource(R.string.delete_photo_ask), stringResource(R.string.delete), true, { actions.act { jobs.deletePhoto(p) } }) {
            dropPhoto = null
        }
    }
}

/** Site, stone and the rest on one line, so that the groups stay in sight; a tap opens them. */
@Composable
private fun Details(job: Job) {
    var all by rememberSaveable { mutableStateOf(false) }
    val thick = job.thicknessText ?: if (job.thickness == Job.UNSURE) stringResource(R.string.not_sure) else ""
    val lines = listOf(
        R.string.site to job.place, R.string.customer_phone to job.phone, R.string.stone to job.stone, R.string.thickness to thick, R.string.notes to job.notes,
    ).filter { it.second.isNotBlank() }
    if (lines.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.job_details)) { all = !all },
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        if (all) Column(Modifier.weight(1f)) { lines.forEach { (label, v) -> Text(stringResource(label) + ": " + v) } }
        // "Not sure" alone would not say of what
        else Text(
            lines.map { (label, v) -> if (label == R.string.thickness && job.thicknessText == null) stringResource(label) + ": " + v else v }.joinToString(" · ").replace('\n', ' '),
            Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(if (all) "▴" else "▾")
    }
}

/** Why a job that was sent is opened again. The words stay when there is no connection. */
@Composable
private fun Correct(yes: (String) -> Unit, no: () -> Unit) {
    var why by rememberSaveable { mutableStateOf("") }
    Text(stringResource(R.string.correct_ask))
    Field(stringResource(R.string.correct_why), why) { why = it.take(500) }
    BigButton(stringResource(R.string.correct), why.isNotBlank()) { yes(why) }
    TextButton(no) { Text(stringResource(R.string.cancel)) }
}

/** What sales asked, and the operator's answer. A new size or photo is an answer too. */
@Composable
private fun Question(actions: Actions, row: JobRow, newPhoto: Boolean) {
    val job = row.job
    Note((listOf(stringResource(R.string.question_from, job.askedBy.orEmpty()), job.question!!) + job.askedRows.map { "• $it" }).joinToString("\n"))
    if (!row.open) {
        if (job.answer.isNotBlank()) Text(stringResource(R.string.answer) + ": " + job.answer)
        return
    }
    // Kept on the phone with every letter, like the sizes
    var answer by rememberSaveable(row.id, job.versionNo) { mutableStateOf(job.answer) }
    Field(stringResource(R.string.answer), answer, lines = 2) {
        answer = it.take(1000)
        actions.act { jobs.edit(row.id) { j -> j.copy(answer = answer) } } // whichever of these runs last saves the latest words
    }
    if (answer.isBlank() && !row.edited && !newPhoto) Text(stringResource(R.string.answer_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun missingText(code: String) = stringResource(
    when (code) {
        Job.NO_CUSTOMER -> R.string.missing_customer
        Job.NO_THICKNESS -> R.string.missing_thickness
        Job.NO_ROWS -> R.string.missing_rows
        Job.EMPTY_GROUP -> R.string.missing_group
        Job.GUESSED -> R.string.missing_count
        else -> R.string.missing_check
    },
)

/** Always left to right (the two marks around it), so that in Arabic too the first side measured comes first on the left. */
fun sizeText(r: Size): String = "\u2066${r.sideA} × ${r.sideB} · ${r.pieces}${if (r.guessed) "?" else ""}\u2069${r.label?.let { " · $it" }.orEmpty()}"

/** Everything a person must still say before sending: counts nobody gave, and sizes that look wrong. */
@Composable
private fun Questions(actions: Actions, row: JobRow, toCounts: BringIntoViewRequester, toChecks: BringIntoViewRequester) {
    val job = row.job
    fun change(to: (Size) -> Size) = actions.act { jobs.edit(row.id) { j -> j.copy(groups = j.groups.map { g -> g.copy(rows = g.rows.map(to)) }) } }
    val guessed = job.groups.flatMap { g -> g.rows.filter { it.guessed }.map { g to it } }
    if (guessed.isNotEmpty()) Note(stringResource(R.string.confirm_counts), modifier = Modifier.bringIntoViewRequester(toCounts)) {
        guessed.forEach { (g, r) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${g.name}: \u2066${r.sideA} × ${r.sideB}\u2069", Modifier.weight(1f))
                TextButton({ change { if (it.id == r.id) it.copy(source = Size.CONFIRMED) else it } }) { Text(stringResource(R.string.is_one, r.pieces)) }
            }
        }
        if (guessed.size > 1) {
            val ids = guessed.map { it.second.id }.toSet()
            TextButton({ change { if (it.id in ids) it.copy(source = Size.CONFIRMED) else it } }) { Text(stringResource(R.string.all_right)) }
        }
    }
    var first = true
    job.groups.forEach { g ->
        val open = Measure.open(job.unit, g.rows)
        g.rows.forEachIndexed { i, r ->
            if (open[i].isNotEmpty()) Note(
                "${g.name}: ${sizeText(r)}\n" + open[i].map { checkText(it) }.joinToString("\n"),
                modifier = if (first) Modifier.bringIntoViewRequester(toChecks) else Modifier,
            ) {
                TextButton({ change { if (it.id == r.id) it.copy(accepted = open[i]) else it } }) { Text(stringResource(R.string.is_right)) }
            }
            if (open[i].isNotEmpty()) first = false
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun GroupAdder(have: List<String>, add: (String) -> Unit) {
    var own by rememberSaveable { mutableStateOf<String?>(null) }
    Text(stringResource(R.string.add_group), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // The office reads these names: they stay in English in every language
        listOf("Steps", "Landings", "Semi circle", "Counter tops", "Flooring").filter { it !in have }.forEach { n ->
            FilterChip(false, { add(n) }, { Text(n) })
        }
        FilterChip(own != null, { own = if (own == null) "" else null }, { Text(stringResource(R.string.other)) })
    }
    own?.let { v ->
        Field(stringResource(R.string.group_name), v) { own = it.take(100) }
        TextButton({ add(v.trim()); own = null }, enabled = v.isNotBlank() && v.trim() !in have) { Text(stringResource(R.string.add)) }
    }
}

@Composable
private fun Thumb(actions: Actions, p: PhotoRow, onClick: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, p.id) {
        value = withContext(Dispatchers.IO) { runCatching { Pictures.thumb(actions.shop.vault.readPhoto(p.id))?.asImageBitmap() }.getOrNull() }
    }
    Card(onClick, Modifier.size(96.dp)) {
        picture?.let { Image(it, stringResource(R.string.delete_photo), Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}
