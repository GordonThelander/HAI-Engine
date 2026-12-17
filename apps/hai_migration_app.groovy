import groovy.transform.Field
import hubitat.helper.RMUtils
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.Instant

definition(
name: 'HAI Migration',
namespace: 'gordonthelander',
author: 'Gordon Thelander',
description: 'Copies Rule Machine 5.1 rules into HAI Engine, with switch over and switch back. Optional.',
category: 'Automations',
parent: 'gordonthelander:HAI Engine',
iconUrl: '',
iconX2Url: '',
installOnOpen: true,
singleThreaded: true,
oauth: true
)
preferences {
page(name: 'migrationMainPage')
}
mappings {
path('/migration') { action: [GET: 'migrationPageGet'] }
path('/migration/api/state') { action: [GET: 'migrationStateGet'] }
path('/migration/api/apply') { action: [POST: 'migrationApplyPost'] }
path('/migration/api/run') { action: [POST: 'migrationRunPost'] }
path('/migration/api/job') { action: [GET: 'migrationJobGet'] }
path('/migration/api/job/stop') { action: [POST: 'migrationJobStopPost'] }
path('/migration/api/assess') { action: [GET: 'migrationAssessGet', POST: 'migrationAssessPost'] }
path('/migration/api/plan') { action: [POST: 'migrationPlanPost'] }
path('/migration/api/dryrun') { action: [POST: 'migrationDryRunPost'] }
path('/migration/api/shadow') { action: [POST: 'migrationShadowPost'] }
path('/migration/api/rule') { action: [GET: 'migrationRuleGet'] }
}
def installed() { migrationInit(); runIn(3, 'migrationAccessSync'); migDriftSchedule(true) }
def updated() { migrationInit(); runIn(3, 'migrationAccessSync'); migDriftSchedule(true) }
void migrationRotateToken() {
String before = state.accessToken as String
state.remove('accessToken')
try { createAccessToken() }
catch (Exception e) { if (before) state.accessToken = before; throw e }
}
String haiMigrationPageLink() {
if (!state.accessToken) return null
return "/apps/api/${app.id}/migration?access_token=${state.accessToken}&v=${MIGRATION_PAGE_SHA256.take(12)}".toString()
}
def migrationAccessSync() {
for (int i = 0; i < 2; i++) {
Map r = null
try { r = parent?.haiMigrationAccess(haiMigrationPageLink()) } catch (Exception e) { return }
Map h = jsonKeyTake(state.haiKey, r?.key, now())
if (h != null) {
state.haiKey = h
try { parent?.haiShadowRelight() } catch (Exception e) { log.warn "HAI Migration: the clones' lights were not asked for again (${e.message})" }
}
int want = (r?.epoch ?: 0) as int
if (i == 0) migrationShadowHandOver()
if (want <= ((state.accessEpoch ?: 0) as int)) return
try { migrationRotateToken() } catch (Exception e) { log.warn "HAI Migration: kept its old address (${e.message})"; return }
state.accessEpoch = want
}
}
def migrationRotateEvent(evt) { migrationAccessSync() }
void migrationInit() {
if (!state.accessToken) {
try { createAccessToken() } catch (Exception e) { migrationOAuthSelf('HAI Migration') }
}
migrationAssessSubscribe(true)
}
boolean migrationOAuthSelf(String who) {
if (state.oauthSelfAt != null && now() - (state.oauthSelfAt as long) < 60000L) return false
state.oauthSelfAt = now()
try {
Object typeId = null
httpGet([uri: "http://127.0.0.1:8080/installedapp/json/${app.id}".toString(), contentType: 'application/json', timeout: 10]) { resp ->
Map d = resp?.data instanceof Map ? resp.data : [:]
typeId = (d.app instanceof Map ? ((Map) d.app).id : null) ?: (d.appType instanceof Map ? ((Map) d.appType).id : null) ?:
(d.installedApp instanceof Map ? (((Map) d.installedApp).appTypeId ?: ((Map) d.installedApp).appId) : null) ?: d.appTypeId
}
if (!("${typeId}" ==~ /\d{1,12}/)) { log.warn "${who}: OAuth could not be turned on (this app's code id was not found); turn it on in Apps Code"; return false }
Object version = null
httpGet([uri: "http://127.0.0.1:8080/app/ajax/code?id=${typeId}".toString(), contentType: 'application/json', timeout: 10]) { resp ->
version = resp?.data instanceof Map ? ((Map) resp.data).version : null
}
if (version == null) { log.warn "${who}: OAuth could not be turned on (the code's version was not read); turn it on in Apps Code"; return false }
httpPost([uri: 'http://127.0.0.1:8080/app/edit/update', requestContentType: 'application/x-www-form-urlencoded', timeout: 20,
body: [id: typeId as String, version: version as String, oauthEnabled: 'true', webServerRedirectUri: '', displayLink: '',
_action_update: 'Update']]) { resp -> }
createAccessToken()
log.info "${who}: OAuth was off for this app's code, so HAI turned it on"
return true
} catch (Exception e) {
log.warn "${who}: OAuth is not enabled for this app code, and could not be turned on (${e.message}); turn it on in Apps Code"
return false
}
}
@Field static final String ASSESS_MIN_AM = '2.4.36'
@Field static final String ASSESS_REQUEST_EVENT = 'haiAssessRequest'
@Field static final String ASSESS_DONE_EVENT = 'haiAssessDone'
@Field static final int ASSESS_SUBSCRIPTION = 3
@Field static final long ASSESS_WAIT_IDS_MS = 120000L
@Field static final long ASSESS_WAIT_ALL_MS = 300000L
void migrationAssessSubscribe(boolean force) {
if (!force && atomicState.assessSubscribed == ASSESS_SUBSCRIPTION) return
try {
unsubscribe()
subscribe(location, ASSESS_DONE_EVENT, 'migrationAssessDone')
subscribe(location, 'haiMigrationRotate', 'migrationRotateEvent')
subscribe(location, SHADOW_DONE_EVENT, 'migrationShadowDone')
atomicState.assessSubscribed = ASSESS_SUBSCRIPTION
} catch (Exception e) {
log.warn "HAI Migration: could not listen for Automation Map's answers (${e.message})"
}
}
def migrationShadowDone(evt) {
Map d = migrationShadowVerified(evt)
if (d == null) {
long last = (MIGRATION_KEY_ASKED.get(app.id as String) ?: 0L) as long
if (now() - last < 60000L) { log.debug "HAI Migration: dropped a shadow light for ${evt.value} that HAI did not sign"; return }
MIGRATION_KEY_ASKED.put(app.id as String, now())
migrationAccessSync()
d = migrationShadowVerified(evt)
if (d == null) { log.debug "HAI Migration: dropped a shadow light for ${evt.value} that HAI did not sign"; return }
}
if (!(d.s instanceof Map) || d.rule == null) return
Map s = ((Map) d.s).findAll { k, v -> k in ['l', 'n', 'm', 'd', 'p', 'miss', 'last', 'since', 'w', 'g', 'u', 'ub', 'nt', 'mt', 'nw', 'nn', 'ws', 'e', 'o', 'qm', 'gm', 'rest'] }
if (s.w != null) s.w = (s.w as String).take(160)
Map had = state.shadow instanceof Map ? state.shadow : [:]
if (had.get(d.rule as String) == s) return
Map keep = new LinkedHashMap(had)
keep.remove(d.rule as String)
keep.put(d.rule as String, s)
while (keep.size() > MIGRATION_SHADOW_KEEP) keep.remove(keep.keySet().iterator().next())
state.shadow = keep
migrationShadowHandOver()
if (s.rest != null) migRecopySettled(d.rule as String, s)
}
void migrationShadowHandOver() {
try { parent?.haiShadowLightsPut(haiShadowLights()) } catch (Exception e) { log.warn "HAI Migration: the clones' lights were not handed to HAI Engine (${e.message})" }
}
Map migrationShadowVerified(evt) {
Map seen = MIGRATION_SIG_SEEN.get(app.id as String)
if (seen == null) { seen = new LinkedHashMap(); MIGRATION_SIG_SEEN.put(app.id as String, seen) }
return rtSignedPayload(jsonKeys(state.haiKey, now()), evt.name as String, evt.value, evt.data, now(), seen)
}
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_SIG_SEEN = new java.util.concurrent.ConcurrentHashMap()
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_KEY_ASKED = new java.util.concurrent.ConcurrentHashMap()
@Field static final int MIGRATION_SHADOW_KEEP = 300
String migrationAssessUnavailable(Map am) {
if (am?.uninstalled == true) return MIG_AM_UNINSTALLED
if (am?.appId == null) return 'Needs Automation Map 2.4.36 or later, with a decode HAI can read.'
return null
}
String migrationAssessOldHint(Map am) {
if (am?.version == null || migrationVersionCompare(am.version as String, ASSESS_MIN_AM) < 0) {
return 'Automation Map\'s last scan was by a version before 2.4.36. If it does not answer, update it to 2.4.36 or later.'
}
return null
}
Map migrationAssessOutstanding() {
Map cur = state.assess instanceof Map ? state.assess : null
if (cur == null || cur.done != null) return null
long wait = (cur.all == true || cur.progress != null) ? ASSESS_WAIT_ALL_MS : ASSESS_WAIT_IDS_MS
return (now() - ((cur.sentAt ?: 0) as long)) < wait ? cur : null
}
String migBody() {
Object b = null
try { b = request?.body } catch (Exception e) { b = null }
String t = b instanceof byte[] ? new String((byte[]) b, 'UTF-8') : b?.toString()
return t == null || t.trim().isEmpty() ? '{}' : t
}
def migrationAssessGet() {
return migrationRespond([ok: true, assess: state.assess])
}
def migrationAssessPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
Map am = state.assessAm instanceof Map ? state.assessAm : null
String why = migrationAssessUnavailable(am)
if (why != null) return migrationRespond([ok: false, code: 'MIGRATION_ASSESS_UNAVAILABLE', message: why])
Map busy = migrationAssessOutstanding()
if (busy != null) {
return migrationRespond([ok: false, code: 'MIGRATION_ASSESS_BUSY', assess: busy,
message: 'Automation Map is still assessing the last request.'])
}
boolean all = req.all == true
List ids = all ? [] : ((req.rmIds instanceof List ? req.rmIds : [req.rmId]).collect { "${it}".trim() }
.findAll { String s -> s.isLong() }.unique())
if (!all && ids.isEmpty()) return migrationRespond([ok: false, code: 'MIGRATION_BAD_REQUEST', message: 'That request named no rules.'])
int rules = (am.rules ?: 0) as int
if (!all && ids.size() > 12 && ids.size() > Math.ceil(rules * 0.4)) all = true
migrationAssessSubscribe(false)
String rid = "${now()}-${(int) (Math.random() * 99999)}".toString()
Map value = [requestId: rid, appId: am.appId] + (all ? [all: true] : [ids: ids])
sendLocationEvent(name: ASSESS_REQUEST_EVENT, value: groovy.json.JsonOutput.toJson(value), isStateChange: true,
descriptionText: ("HAI Migration asked Automation Map to assess " + (all ? 'all rules' : "${ids.size()} rule(s)")).toString())
state.assess = [requestId: rid, sentAt: now(), all: all, count: all ? rules : ids.size(),
waitMs: all ? ASSESS_WAIT_ALL_MS : ASSESS_WAIT_IDS_MS, progress: null, done: null]
return migrationRespond([ok: true, assess: state.assess])
}
def migrationAssessDone(evt) {
Object v = null
try { v = new groovy.json.JsonSlurper().parseText("${evt?.value ?: ''}") } catch (Exception e) { return }
Map ask = state.driftAsk instanceof Map ? state.driftAsk : null
if (v instanceof Map && ask != null && ((Map) v).requestId == ask.requestId) {
if (((Map) v).pending != true) { state.remove('driftAsk'); runIn(5, 'migDriftPoll', [overwrite: true]) }
return
}
Map cur = state.assess instanceof Map ? new LinkedHashMap((Map) state.assess) : null
if (!(v instanceof Map) || cur == null || ((Map) v).requestId != cur.requestId) return
Map ans = new LinkedHashMap((Map) v)
ans.at = now()
if (ans.pending == true) {
cur.progress = ans
cur.waitMs = ASSESS_WAIT_ALL_MS
} else {
cur.done = ans
runIn(5, 'migDriftPoll', [overwrite: true])
}
state.assess = cur
}
def migrationPlanPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
if (req.withdraw == true) {
state.remove('planApproved')
return migrationRespond([ok: true, planApproved: null, message: 'Approval withdrawn.'])
}
String fp = req.approve as String
if (!(fp ==~ /[0-9a-f]{6,64}/)) return migrationRespond([ok: false, code: 'MIGRATION_BAD_REQUEST', message: 'That request named no plan.'])
state.planApproved = [fingerprint: fp, at: now()]
return migrationRespond([ok: true, planApproved: state.planApproved, message: 'Plan approved.'])
}
def migrationDryRunPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
String rmId = req.rmId as String
Map facts = parent.haiMigrationFacts(true)
Map refused = migrationContractRefusal(facts)
if (refused != null) return migrationRespond(refused)
Map pairs = migPairs([migPairs: facts.pairs])
Map pair = rmId == null ? null : pairs.get(rmId)
if (pair?.haiRuleId == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_COPY', message: 'There is no HAI copy of this rule to try.'])
Map out
try { out = parent.haiMigrationCall('dryRun', [ruleId: pair.haiRuleId]) }
catch (Exception e) { out = [ok: false, message: "The dry run could not run (${e.message}).".toString()] }
if (out?.scenarios instanceof List) {
parent.haiMigrationRecord(migRecord(pairs, rmId, pair.rmName as String, [op: 'dryRun', ok: out.ok == true], now()), null, null, pairs)
}
return render(status: 200, contentType: 'application/json', data: groovy.json.JsonOutput.toJson((out ?: [:]) + [rmId: rmId]))
}
def migrationShadowPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
String rmId = req.rmId as String
String op = req.op == 'test' ? 'shadowTest' : 'shadowRuns'
Map facts = parent.haiMigrationFacts(true)
Map refused = migrationContractRefusal(facts)
if (refused != null) return migrationRespond(refused)
Map pair = rmId == null ? null : migPairs([migPairs: facts.pairs]).get(rmId)
if (pair?.haiRuleId == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_COPY', message: 'There is no HAI clone of this rule.'])
Map out
try { out = parent.haiMigrationCall(op, [ruleId: pair.haiRuleId]) }
catch (Exception e) { out = [ok: false, message: "HAI could not ask the clone (${e.message}).".toString()] }
return render(status: 200, contentType: 'application/json', data: groovy.json.JsonOutput.toJson((out ?: [:]) + [rmId: rmId]))
}
String migRmIdOf(String haiId) {
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
return pairs.find { k, v -> v instanceof Map && ((Map) v).haiRuleId == haiId }?.key as String
}
def migrationRuleGet() {
String haiId = params?.haiId as String
String rmId = haiId ? migRmIdOf(haiId) : null
if (rmId == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_COPY', message: 'HAI Migration has no Rule Machine rule paired with this one.'])
Map gathered = migrationGatherState([rmId], [:])
if (gathered.ok == false) return migrationRespond(gathered)
Map row = ((List) gathered.rows).find { ((Map) it).rmId == rmId }
if (row == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_SUCH_RULE', message: 'This hub has no Rule Machine rule with that id any more.'])
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
Closure clean = { Object n -> ((n ?: '') as String).replaceAll(/\s*\(Rule[- ][^)]*\)\s*$/, '').trim() }
Set moved = pairs.values().findAll { it instanceof Map && ((Map) it).phase == 'switched' }.collect { clean(((Map) it).rmName) } as Set
List pbLeft = []
((List) (row.warnings ?: [])).each { Object wo ->
Map w = wo
if (w.kind != 'rules') return
((List) (w.pbNames ?: [])).each { Object n -> String c = clean(n); if (c && !moved.contains(c) && !pbLeft.contains(c)) pbLeft << c }
}
Map sh = ((Map) (state.shadow ?: [:])).get(haiId)
return migrationRespond([ok: true, rmId: rmId, rmName: clean(row.rmName), ops: row.ops, phase: row.phase,
warnings: ((List) (row.warnings ?: [])).findAll { ((Map) it).kind != 'rules' }.collect { ((Map) it).message }.findAll { it },
pbLeft: pbLeft, light: sh?.l, w: sh?.w])
}
Map haiShadowLights() {
Map out = [:]
((Map) (state.shadow ?: [:])).each { k, v -> if (v instanceof Map && ((Map) v).l) out.put(k as String, ((Map) v).nw ? 'unset' : ((Map) v).l) }
return out
}
void haiShadowForget(List ids) {
Map s = new LinkedHashMap((Map) (state.shadow ?: [:]))
int before = s.size()
ids.each { s.remove(it as String) }
if (s.size() != before) { state.shadow = s; migrationShadowHandOver() }
}
def migrationMainPage() {
migrationInit()
migrationAccessSync()
dynamicPage(name: 'migrationMainPage', title: 'HAI Migration', install: true, uninstall: true) {
section('Rule Machine') {
if (state.accessToken) {
String editor = null
try { editor = parent?.haiEditorPageLink() as String } catch (Exception e) { editor = null }
href name: 'haiMigrationHref', title: 'Rule Machine Migration Facility', required: false,
url: "${haiMigrationPageLink()}${editor ? '#editor=' + URLEncoder.encode(editor, 'UTF-8') : ''}".toString(),
description: 'Discover, select, assess and controlled migration of RM rules, with rollback option'
} else {
paragraph 'Enable OAuth for the HAI Migration app code, then press Done, to create the migration link.'
}
}
}
}
@Field static final int EXPECTED_ENGINE_CONTRACT = 5
Map migrationContractRefusal(Map facts) {
Object c = facts?.contract
if (c instanceof Number && ((Number) c).intValue() == EXPECTED_ENGINE_CONTRACT) return null
return [ok: false, code: 'MIGRATION_CONTRACT_MISMATCH',
message: ("This HAI Migration needs a HAI Engine that speaks migration contract ${EXPECTED_ENGINE_CONTRACT}; " +
"this Engine speaks ${c instanceof Number ? c : 'an older version'}. Update the one that is older.").toString()]
}
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_PAGE_CACHE = new java.util.concurrent.ConcurrentHashMap()
def migrationPageGet() {
String key = 'page:' + MIGRATION_PAGE_SHA256
String page = (String) MIGRATION_PAGE_CACHE.get(key)
boolean good = page != null
if (!good) {
byte[] b = null
try { b = downloadHubFile(MIGRATION_PAGE_FILE) } catch (Exception e) { b = null }
String h = b == null ? null : java.security.MessageDigest.getInstance('SHA-256').digest(b).collect { String.format('%02x', it) }.join('')
good = h == MIGRATION_PAGE_SHA256
page = good ? new String(b, 'UTF-8') : migrationPageChecked(b)
if (good) MIGRATION_PAGE_CACHE.put(key, page)
}
if (!good) return render(status: 200, contentType: 'text/html', data: page, headers: ['Cache-Control': 'no-store, must-revalidate'])
String tag = "\"${MIGRATION_PAGE_SHA256.take(16)}\"".toString()
if (migRequestHeader('If-None-Match') == tag) {
return render(status: 304, contentType: 'text/html', data: '', headers: ['Cache-Control': 'private, no-cache', 'ETag': tag])
}
return render(status: 200, contentType: 'text/html', data: page, headers: ['Cache-Control': 'private, no-cache', 'ETag': tag])
}
String migRequestHeader(String name) {
Object hs = null
try { hs = request?.headers } catch (Exception e) { hs = null }
if (!(hs instanceof Map)) return null
Object v = ((Map) hs).find { k, x -> k != null && k.toString().equalsIgnoreCase(name) }?.value
if (v instanceof List) v = ((List) v).isEmpty() ? null : ((List) v)[0]
return v == null ? null : v.toString()
}
def migrationStateGet() {
migrationAssessSubscribe(false)
migDriftSchedule(false)
try {
return migrationRespond(migrationGatherState())
} catch (Throwable t) {
String why = ((t instanceof Error ? 'the hub stopped it' : 'it failed') +
(t.message ? ': ' + t.message : '')).toString()
log.warn "HAI Migration: the rule list failed at ${state.migStep}: ${why}"
return migrationRespond([ok: false, code: 'MIGRATION_STATE_FAILED',
message: ("The rule list could not be built. It got as far as " +
"${state.migStep ?: 'the start'} and then ${why}.").toString()])
}
}
def migrationApplyPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
String op = req.op as String
if (req.rmId == null && req.rmIds == null && req.haiId != null) {
req.rmId = migRmIdOf(req.haiId as String)
if (req.rmId == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_COPY', message: 'HAI Migration has no Rule Machine rule paired with this one.'])
}
List wanted = (req.rmIds instanceof List) ? ((List) req.rmIds).collect { it as String }
: (req.rmId == null ? [] : [req.rmId as String])
if (wanted.isEmpty() || op == null) {
return migrationRespond([ok: false, code: 'MIGRATION_BAD_REQUEST', message: 'That request did not name a rule and a step.'])
}
Map reads = [:]
Map gathered = migrationGatherState(wanted, reads)
if (gathered.ok == false) return migrationRespond(gathered)
if (wanted.size() > 1 || req.round != null) {
List known = gathered.rows
List rows = wanted.collect { String id -> known.find { it.rmId == id } }.findAll { it != null }
if (rows.isEmpty()) {
return migrationRespond([ok: false, code: 'MIGRATION_NO_SUCH_RULE', message: 'None of those rules are on this hub any more.'])
}
List skipped = []
if (req.round != null) {
Map picked = migRoundRows(rows, req.round, op)
rows = picked.rows
skipped = picked.skipped
if (rows.isEmpty()) {
return migrationRespond([ok: false, code: 'MIGRATION_ROUND_EMPTY', skipped: skipped,
message: "No rule in round ${req.round} can take that step now.".toString()])
}
}
Map many = migApplyMany(rows, op, migrationPlat(reads)) + [skipped: skipped]
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
Map base = pairs
((List) many.done).each { Object d ->
Map e = d
pairs = migRecord(pairs, e.rmId as String, e.rmName as String,
[ok: true, op: op, phase: e.phase, haiId: e.haiId, heldReason: e.heldReason, rmPrint: e.rmPrint,
testedAt: e.testedAt], now())
}
parent.haiMigrationRecord(pairs, null, null, base)
if (op == 'clone') migNoteRefusals(((List) many.done) + ((List) many.failed), rows)
if (op == 'clone' && many.done) migDriftArm()
return migrationRespond(many + [state: migrationRowsAfter(wanted, reads)])
}
String rmId = wanted[0]
Map row = ((List) gathered.rows).find { it.rmId == rmId }
if (row == null) {
return migrationRespond([ok: false, code: 'MIGRATION_NO_SUCH_RULE', message: 'This hub has no Rule Machine rule with that id any more.'])
}
if (op == 'approveDevices') {
Map w = ((List) (row.warnings ?: [])).find { Object o -> ((Map) o).kind == 'devices' && ((Map) o).ids }
if (w == null) return migrationRespond([ok: false, code: 'MIGRATION_NO_DEVICES', message: 'This rule has no devices waiting to be approved.'])
Map got = parent.haiMigrationCall('approveDevices', [ids: w.ids])
return migrationRespond((got ?: [ok: false]) + [state: migrationRowsAfter(wanted, reads)])
}
if (req.upgrades instanceof List) row = row + [upgrades: ((List) req.upgrades).collect { it as String }]
if (req.by != null) row = row + [testedBy: (req.by as String)]
long pressedAt = now()
Map out = migApply(row, op, migrationPlat(reads))
if (op == 'recopy' && out != null) migRecopyNote(rmId, row, out, pressedAt, false)
if (op == 'clone' && out?.ok) migDriftArm()
if (out?.ok) {
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
parent.haiMigrationRecord(migRecord(pairs, rmId, row.rmName as String, out, now()), rmId,
op == 'switchOver' || out.rmWasPaused == true ? Boolean.TRUE : (op == 'switchBack' && out.confirmed == true ? Boolean.FALSE : null),
pairs)
}
if (op == 'clone' && out != null) migNoteRefusals([out + [rmId: rmId]], [row])
return migrationRespond((out ?: [:]) + [state: migrationRowsAfter(wanted, reads)])
}
@Field static final int MIG_JOB_STEP = 4
@Field static final java.util.concurrent.ConcurrentHashMap MIG_JOB_READS = new java.util.concurrent.ConcurrentHashMap()
@Field static final int MIG_JOB_MAX = 500
def migrationRunPost() {
Map req = [:]
try { req = new groovy.json.JsonSlurper().parseText(migBody()) } catch (Exception e) { req = [:] }
String op = req.op as String
if (!(op in ['clone', 'deleteClone'])) return migrationRespond([ok: false, code: 'MIGRATION_BAD_REQUEST', message: 'Only Clone and Delete run on the hub.'])
List ids = ((req.rmIds instanceof List) ? req.rmIds : []).collect { it as String }.unique()
if (ids.isEmpty() || ids.size() > MIG_JOB_MAX) return migrationRespond([ok: false, code: 'MIGRATION_BAD_REQUEST', message: 'That request did not name the rules.'])
Map running = state.migJob
if (running?.state == 'running') return migrationRespond([ok: false, code: 'MIGRATION_JOB_RUNNING', message: 'A run is already going on the hub.', job: migJobView(running)])
Map ups = [:]
if (req.upgrades instanceof Map) ((Map) req.upgrades).each { k, v -> if (ids.contains(k as String) && v instanceof List) ups.put(k as String, ((List) v).collect { it as String }) }
Map job = [id: now().toString(), op: op, ids: ids, ups: ups, handled: 0, results: [], state: 'running', startedAt: now(), lastStepAt: now()]
state.remove('migJobStop')
state.migJob = job
runIn(1, 'migJobStep', [overwrite: true])
return migrationRespond([ok: true, job: migJobView(job)])
}
def migrationJobGet() {
Map job = state.migJob
if (job?.state == 'running' && now() - ((job.lastStepAt ?: 0) as long) > 180000L) runIn(1, 'migJobStep', [overwrite: true])
return migrationRespond([ok: true, job: job == null ? null : migJobView(job)])
}
def migrationJobStopPost() {
state.migJobStop = true
return migrationRespond([ok: true])
}
Map migJobView(Map job) {
List res = (job.results ?: [])
return [id: job.id, op: job.op, state: job.state, ids: job.ids, total: ((List) job.ids).size(), handled: res.size(),
results: job.state == 'running' ? null : res, startedAt: job.startedAt, endedAt: job.endedAt, now: now()]
}
Map migDeleteRows(List wanted) {
Map facts
try { facts = parent.haiMigrationFacts() } catch (Throwable t) { return [ok: false, message: t.message as String] }
Map pairs = migPairs([migPairs: facts.pairs])
Map haiRules = (facts.haiRules ?: [:])
List paused = ((List) (facts.paused ?: [])).collect { it as String }
List rows = []
wanted.each { String k ->
Map p = pairs.get(k)
if (p == null) { rows << [rmId: k, ops: [deleteClone: [available: false, why: 'There is no HAI copy of this rule.']]]; return }
String haiId = p.haiRuleId as String
Map hr = haiId ? haiRules.get(haiId) : null
String st = hr?.state as String
boolean gone = hr == null || st == 'removed'
Map row = [rmId: k, rmName: p.rmName ?: hr?.name, haiId: haiId, haiState: st]
row.ops = [deleteClone: gone
? [available: false, why: 'The HAI copy this rule was paired with has already been deleted.']
: st != 'held' && (p.phase == 'switched' || (paused.contains(k) && st == 'active'))
? [available: false, why: 'The HAI copy is the one doing this rule\'s job. Switch back first, then delete the copy.']
: [available: true]]
rows << row
}
return [ok: true, rows: rows]
}
def migJobStep() {
Map job = state.migJob
if (job?.state != 'running') return
List ids = job.ids
List results = (job.results ?: [])
int from = results.size()
if (state.migJobStop == true || from >= ids.size()) {
state.remove('migJobStop')
job.state = from >= ids.size() ? 'done' : 'stopped'
job.endedAt = now()
MIG_JOB_READS.remove("${app.id}|${job.id}".toString())
state.migJob = job
return
}
List wanted = ids.subList(from, Math.min(ids.size(), from + MIG_JOB_STEP)).collect { it as String }
job.lastStepAt = now()
state.migJob = job
String rk = "${app.id}|${job.id}".toString()
Map reads = (MIG_JOB_READS.get(rk) ?: [:])
Map gathered
if (job.op == 'deleteClone') gathered = migDeleteRows(wanted)
else {
try { gathered = migrationGatherState(wanted, reads) } catch (Throwable t) { gathered = [ok: false, message: t.message as String] }
}
if (gathered?.ok == false) {
wanted.each { String k -> results << [rmId: k, ok: false, message: ((gathered.message ?: 'The rules could not be read.') as String).take(300)] }
} else {
List known = gathered.rows
List rows = []
wanted.each { String k ->
Map r = known.find { ((Map) it).rmId == k }
if (r == null) { results << [rmId: k, ok: false, message: 'This hub has no Rule Machine rule with that id any more.']; return }
List up = ((Map) (job.ups ?: [:])).get(k)
rows << (up ? r + [upgrades: up] : r)
}
if (rows) {
Map many
try { many = migApplyMany(rows, job.op as String, migrationPlat(reads), rows.size()) }
catch (Throwable t) { many = [done: [], failed: rows.collect { [rmId: it.rmId, rmName: it.rmName, ok: false, message: t.message as String] }] }
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
Map base = pairs
((List) many.done).each { Object d ->
Map e = d
pairs = migRecord(pairs, e.rmId as String, e.rmName as String,
[ok: true, op: job.op, phase: e.phase, haiId: e.haiId, heldReason: e.heldReason, rmPrint: e.rmPrint, testedAt: e.testedAt], now())
}
parent.haiMigrationRecord(pairs, null, null, base)
if (job.op == 'clone') migNoteRefusals(((List) many.done) + ((List) many.failed), rows)
if (job.op == 'clone' && many.done) migDriftArm()
(((List) many.done) + ((List) many.failed)).each { Object o ->
Map e = o
Map line = [rmId: e.rmId, rmName: e.rmName, ok: e.ok == true]
if (e.flagged == true) line.flagged = true
if (e.ok != true) line.message = ((e.message ?: 'The hub did not say why.') as String).take(300)
if (e.ok != true && e.code) line.code = e.code as String
if (e.renames) line.renames = e.renames
results << line
}
}
}
job.results = results
job.lastStepAt = now()
if (results.size() >= ids.size()) { job.state = 'done'; job.endedAt = now() }
if (job.state == 'running' && reads.containsKey('decode')) MIG_JOB_READS.put(rk, reads) else MIG_JOB_READS.remove(rk)
state.migJob = job
if (job.state == 'running') runIn(1, 'migJobStep', [overwrite: true])
}
Map migrationRowsAfter(List wanted, Map reads) {
try {
Map st = migrationGatherState(wanted, reads)
if (st?.ok != true) return null
Map view = new LinkedHashMap(st)
view.remove('order')
view.remove('plan')
return view
} catch (Throwable t) {
log.warn "HAI Migration: the rows after that step could not be read (${t.message}); the page reads the whole list"
return null
}
}
Object migrationRespond(Map out) {
String data = groovy.json.JsonOutput.toJson(out)
if (data.length() * 3 > MIGRATION_CLOUD_MAX_BYTES && migrationViaCloud() && data.getBytes('UTF-8').length > MIGRATION_CLOUD_MAX_BYTES) {
int kb = (int) Math.ceil(data.getBytes('UTF-8').length / 1024.0d)
return render(status: 413, contentType: 'application/json', headers: ['Cache-Control': 'no-store'],
data: groovy.json.JsonOutput.toJson([ok: false, code: 'TOO_LARGE_FOR_CLOUD',
message: "This answer is ${kb} KB, more than Hubitat's cloud relay carries (about 128 KB). Open the Migration page on your home network.".toString()]))
}
return render(status: (out?.ok ? 200 : 409), contentType: 'application/json', data: data)
}
@Field static final int MIGRATION_CLOUD_MAX_BYTES = 120000
boolean migrationViaCloud() {
String src = null
try { src = request?.requestSource as String } catch (Exception e) { src = null }
return src != null && src.toLowerCase() == 'cloud'
}
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_DECODE_CACHE = new java.util.concurrent.ConcurrentHashMap()
@Field static final java.util.concurrent.ConcurrentHashMap MIG_VOCAB = new java.util.concurrent.ConcurrentHashMap()
@Field static final long MIGRATION_DECODE_TTL_MS = 120000L
@Field static final long MIGRATION_DECODE_STAMPED_TTL_MS = 1800000L
void migrationDecodeCachePrune(long now) {
MIGRATION_DECODE_CACHE.keySet().toList().each { Object k ->
Map e = MIGRATION_DECODE_CACHE.get(k)
long limit = e != null && (e.key as String)?.contains('|fm|') ? MIGRATION_DECODE_STAMPED_TTL_MS : MIGRATION_DECODE_TTL_MS
if (e == null || !(e.at instanceof Long) || now - (Long) e.at > limit) MIGRATION_DECODE_CACHE.remove(k)
}
}
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_FM_LIST = new java.util.concurrent.ConcurrentHashMap()
@Field static final long MIGRATION_FM_LIST_TTL_MS = 5000L
Map migrationFileStamps(long at) {
Map memo = MIGRATION_FM_LIST.get('list')
if (memo != null && memo.at instanceof Long && at - (Long) memo.at >= 0 && at - (Long) memo.at < MIGRATION_FM_LIST_TTL_MS) return memo.stamps
Map stamps = null
try {
httpGet([uri: 'http://127.0.0.1:8080/hub/fileManager/json', timeout: 10]) { resp ->
if (resp?.status != 200) return
Object d = resp.data
List files = d instanceof List ? d : (d instanceof Map && ((Map) d).files instanceof List ? ((Map) d).files : null)
if (files == null) return
Map got = [:]
files.each { Object f ->
if (!(f instanceof Map) || ((Map) f).name == null) return
Object size = ((Map) f).size
Object date = ((Map) f).date
got.put(((Map) f).name as String, size == null || date == null ? null : "${size}|${date}".toString())
}
stamps = got
}
} catch (Exception e) { stamps = null }
if (stamps != null) MIGRATION_FM_LIST.put('list', [at: at, stamps: stamps])
return stamps
}
@Field static final java.util.concurrent.ConcurrentHashMap MIGRATION_DECODE_HEADS = new java.util.concurrent.ConcurrentHashMap()
Map migrationDecodeHead(String text, String channel, boolean detail) {
if (text == null || !text.trim().startsWith('{')) return [readable: false]
String t = text.trim()
int r = t.indexOf(',"rules":')
Map h = null
try { h = r > 0 ? new groovy.json.JsonSlurper().parseText(t.substring(0, r) + '}') : null } catch (Exception e) { h = null }
if (h == null) return [readable: true, appVersion: migrationAppVersion(t)]
Map inst = (h.instance instanceof Map ? h.instance : [:])
Map scan = (h.scan instanceof Map ? h.scan : [:])
return [readable: hamHeaderReadable(h, channel, detail), appVersion: inst.appVersion as String,
scanAt: scan.lastScanCompletedAt as String, writtenAt: h.generatedAt as String]
}
int migrationTimeCompare(String a, String b) {
Long x = null
Long y = null
try { x = a == null ? null : java.time.Instant.parse(a).toEpochMilli() } catch (Exception e) { x = null }
try { y = b == null ? null : java.time.Instant.parse(b).toEpochMilli() } catch (Exception e) { y = null }
if (x == null || y == null) return x == null ? (y == null ? 0 : -1) : 1
return x <=> y
}
String migrationDownload(String name) {
try {
byte[] b = downloadHubFile(name)
return b == null ? null : new String(b, 'UTF-8')
} catch (Exception e) { return null }
}
Map migrationDecode(boolean detail) {
long at = now()
migrationDecodeCachePrune(at)
Map stamps = migrationFileStamps(at)
Map texts = [:]
Map heads = [:]
['production', 'dev'].each { String c ->
String n = detail ? hamDetailFileFor(c) : hamFileFor(c)
if (stamps != null && !stamps.containsKey(n)) return
String stamp = stamps == null ? null : (String) stamps.get(n)
Map known = MIGRATION_DECODE_HEADS.get(n)
if (stamp != null && known != null && known.stamp == stamp) { heads.put(c, known.head); return }
String t = migrationDownload(n)
if (t == null || !t.trim().startsWith('{')) return
texts.put(c, t)
Map head = migrationDecodeHead(t, c, detail)
heads.put(c, head)
if (stamp != null) MIGRATION_DECODE_HEADS.put(n, [stamp: stamp, head: head])
}
List readable = ['production', 'dev'].findAll { heads.containsKey(it) && ((Map) heads[it]).readable == true }
List pool = readable ?: ['production', 'dev'].findAll { heads.containsKey(it) }
String ch = 'dev'
if (pool.size() == 1) ch = pool[0] as String
else if (pool.size() == 2) {
Map p = heads.production
Map d = heads.dev
int by = migrationTimeCompare(p.scanAt as String, d.scanAt as String)
if (by == 0) by = migrationTimeCompare(p.writtenAt as String, d.writtenAt as String)
if (by == 0) by = migrationVersionCompare(p.appVersion as String, d.appVersion as String)
ch = by >= 0 ? 'production' : 'dev'
}
String name = detail ? hamDetailFileFor(ch) : hamFileFor(ch)
String stamp = stamps == null ? null : (String) stamps.get(name)
String text = (String) texts.get(ch)
String key = stamp != null ? "${name}|fm|${stamp}".toString()
: "${name}|${text == null ? -1 : text.length()}|${text == null ? 0 : text.hashCode()}".toString()
Map hit = MIGRATION_DECODE_CACHE.get(name)
if (hit != null && hit.key == key) {
if (stamp != null) MIGRATION_DECODE_CACHE.put(name, [key: hit.key, out: hit.out, at: at])
return hit.out
}
if (text == null && heads.containsKey(ch)) text = migrationDownload(name)
String parsed = text
Map files = [readLocalFile: { String n -> n == name ? parsed : null }]
Map out = detail ? hamDetail(files, ch) : hamDecode(files, ch)
Map made = hamSettled(out + [sourceFile: name, sourceVersion: migrationAppVersion(text), sourceChannel: ch, readKey: key])
MIGRATION_DECODE_CACHE.put(name, [key: key, out: made, at: at])
return made
}
String migrationAppVersion(String text) {
if (text == null) return null
java.util.regex.Matcher m = text.take(4096) =~ /"appVersion"\s*:\s*"([^"]*)"/
return m.find() ? m.group(1) : null
}
int migrationVersionCompare(String a, String b) {
List x = (a ?: '').tokenize('.')
List y = (b ?: '').tokenize('.')
for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
int p = i < x.size() && ((String) x[i]).isInteger() ? ((String) x[i]) as int : 0
int q = i < y.size() && ((String) y[i]).isInteger() ? ((String) y[i]) as int : 0
if (p != q) return p <=> q
}
return 0
}
void migNoteRefusals(List results, List rows) {
Map kept = new LinkedHashMap((Map) (state.migRefused ?: [:]))
boolean moved = false
results.each { Object o ->
Map e = o
String k = e.rmId as String
if (k == null) return
if (e.ok == true || e.flagged == true) { if (kept.remove(k) != null) moved = true; return }
if (!((e.code ?: '') as String).startsWith('RM_')) return
Map row = (rows ?: []).find { ((((Map) it)?.rmId) as String) == k }
kept.put(k, [message: ((e.message ?: 'HAI could not clone this rule.') as String).take(300), code: e.code as String,
rmPrint: row?.rmPrint as String])
moved = true
}
if (moved) state.migRefused = kept
}
void migMarkEdited(List rows) {
Map base = new LinkedHashMap((Map) (state.migBase ?: [:]))
boolean moved = false
rows.each { Object o ->
Map r = o
String k = r.rmId as String
boolean copied = r.haiId != null && r.haiMissing != true
if (!copied) { if (base.remove(k) != null) moved = true; return }
boolean drift = ((List) (r.warnings ?: [])).any { ((Map) it).kind == 'drift' }
Map b = base.get(k)
if (!drift) {
if (r.haiBytes != null && (b == null || b.bytes != r.haiBytes || b.haiId != (r.haiId as String))) {
base.put(k, [haiId: r.haiId as String, bytes: r.haiBytes]); moved = true
}
return
}
r.edited = (b == null || r.haiBytes == null || b.haiId != (r.haiId as String)) ? null : (b.bytes != r.haiBytes)
}
if (moved) state.migBase = base
}
void migMarkRefused(List rows, boolean full) {
Map kept = state.migRefused
if (!kept) return
Map left = [:]
rows.each { Object o ->
Map r = o
Map x = kept.get(r.rmId as String)
if (x == null) return
boolean copied = r.haiId != null && r.haiMissing != true
if (copied || (x.rmPrint && r.rmPrint && x.rmPrint != r.rmPrint)) return
left.put(r.rmId as String, x)
if (!(r.warnings instanceof List)) r.warnings = []
((List) r.warnings) << [kind: 'notCloned', names: [], blocking: false, message: x.message]
}
if (full && left.size() != kept.size()) state.migRefused = left
}
@Field static final String DRIFT_NIGHTLY_CRON = '0 30 3 * * ?'
@Field static final int DRIFT_SCHEDULE = 1
@Field static final int DRIFT_KEEP = 300
void migDriftSchedule(boolean force) {
if (!force && state.driftScheduled == DRIFT_SCHEDULE) return
try {
schedule(DRIFT_NIGHTLY_CRON, 'migDriftNightly')
state.driftScheduled = DRIFT_SCHEDULE
} catch (Exception e) { log.warn "HAI Migration: the 03:30 check of copies against Rule Machine was not scheduled (${e.message})" }
}
void migDriftArm() {
if (state.driftPoll == true) return
try { runEvery1Hour('migDriftPoll'); state.driftPoll = true }
catch (Exception e) { log.warn "HAI Migration: the hourly check of copies against Rule Machine was not armed (${e.message})" }
}
def migDriftNightly() {
Map facts = null
try { facts = parent.haiMigrationFacts(true) } catch (Exception e) { return }
if (migrationContractRefusal(facts) != null || migPairs([migPairs: facts.pairs]).isEmpty()) return
migDriftArm()
Map am = state.assessAm instanceof Map ? state.assessAm : null
if (migrationAssessUnavailable(am) != null) {
log.debug 'HAI Migration: no Automation Map to read Rule Machine rules from, so copies are not compared tonight'
return
}
if (state.amAutoScan == null) {
try { Map d = migrationDecode(true); if (d?.ok == true) state.amAutoScan = d.autoScanEnabled == true } catch (Throwable t) { }
}
if (state.amAutoScan == true) return
if (migrationAssessOutstanding() != null) return
String rid = "drift-${now()}".toString()
state.driftAsk = [requestId: rid, at: now()]
sendLocationEvent(name: ASSESS_REQUEST_EVENT, value: groovy.json.JsonOutput.toJson([requestId: rid, appId: am.appId, all: true]),
isStateChange: true, descriptionText: 'HAI Migration asked Automation Map for its nightly reading, to keep HAI copies in step with Rule Machine')
}
def migDriftPoll() { migDriftCheck(false) }
def migDriftNow() { migDriftCheck(true) }
void migDriftCheck(boolean force) {
if (((Map) (state.migJob ?: [:])).state == 'running') return
Map stamps = migrationFileStamps(now())
String key = stamps == null ? null : ['production', 'dev'].collect { String c -> String n = hamDetailFileFor(c); "${n}=${stamps.get(n)}" }.join(';')
if (!force && key != null && key == state.driftStamp) return
Map facts = null
try { facts = parent.haiMigrationFacts(true) } catch (Exception e) { return }
if (migrationContractRefusal(facts) != null) return
Map pairs = migPairs([migPairs: facts.pairs])
if (pairs.isEmpty()) {
if (state.driftPoll == true) { unschedule('migDriftPoll'); state.remove('driftPoll') }
if (key != state.driftStamp) state.driftStamp = key
return
}
Map detail = null
try { detail = migrationDecode(true) } catch (Throwable t) { log.warn "HAI Migration: copies not compared with Rule Machine: Automation Map's decode could not be read (${t.message})"; return }
if (detail?.ok == true && state.amAutoScan != (detail.autoScanEnabled == true)) state.amAutoScan = detail.autoScanEnabled == true
List due = migDriftDue(pairs, detail, state.migRecopy)
if (!due.isEmpty()) {
Map reads = [:]
Map gathered = migrationGatherState(due, reads)
if (gathered?.ok == false) { log.warn "HAI Migration: copies not compared with Rule Machine (${gathered.message})"; return }
due.each { Object id ->
Map row = ((List) (gathered.rows ?: [])).find { ((Map) it).rmId == (id as String) }
if (row != null) migDriftRecopyOne(row, reads)
}
}
if (key != state.driftStamp) state.driftStamp = key
}
void migDriftRecopyOne(Map row, Map reads) {
String rmId = row.rmId as String
if (!((List) (row.warnings ?: [])).any { ((Map) it).kind == 'drift' }) return
long t0 = now()
if (row.edited == true) { migRecopyNote(rmId, row, [ok: false, outcome: 'edited'], t0); return }
Map out = migApply(row, 'recopy', migrationPlat(reads))
migRecopyNote(rmId, row, out ?: [ok: false, message: 'no answer'], t0)
}
void migRecopyNote(String rmId, Map row, Map out, long from, boolean record = true) {
String outcome = out.ok == true ? ((out.outcome ?: 'checking') as String) : ((out.outcome ?: 'failed') as String)
if (out.ok == true) {
if (record) {
try {
Map pairs = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
parent.haiMigrationRecord(migRecord(pairs, rmId, row.rmName as String, out, now()), null, null, pairs)
} catch (Exception e) { log.warn "HAI Migration: the updated copy of ${row.rmName ?: rmId} was not recorded (${e.message})" }
}
log.info "HAI Migration: updated the HAI copy of ${row.rmName ?: rmId} from its changed Rule Machine rule (${outcome == 'checking' ? 'stopped, checking against Rule Machine' : outcome == 'running' ? 'running' : 'no change to what it does'})"
} else if (outcome == 'failed') {
log.warn "HAI Migration: the HAI copy of ${row.rmName ?: rmId} was not updated from its changed Rule Machine rule: ${out.message}"
}
Map kept = new LinkedHashMap((Map) (state.migRecopy ?: [:]))
kept.remove(rmId)
kept.put(rmId, [at: now(), from: from, haiId: row.haiId as String, outcome: outcome, print: row.rmPrint as String,
why: out.ok == true ? null : ((out.message ?: (outcome == 'edited' ? null : 'no reason given')) as String)?.take(240)])
while (kept.size() > DRIFT_KEEP) kept.remove(kept.keySet().iterator().next())
state.migRecopy = kept
}
void migRecopySettled(String haiId, Map s) {
Map kept = state.migRecopy instanceof Map ? state.migRecopy : null
if (kept == null || s?.rest == null) return
String rmId = kept.find { k, v -> v instanceof Map && ((Map) v).haiId == haiId && ((Map) v).outcome == 'checking' }?.key as String
if (rmId == null) return
Map rec = new LinkedHashMap((Map) kept.get(rmId))
if (s.since instanceof Number && rec.from instanceof Number && (s.since as long) < (rec.from as long)) return
String rest = s.rest as String
if (!(rest in ['green', 'red', 'grey'])) return
rec.outcome = rest == 'green' ? 'matched' : rest == 'red' ? 'differed' : 'unchecked'
rec.why = rest == 'red' ? (s.w as String) : rest == 'grey' ? (s.g as String) : null
Map next = new LinkedHashMap(kept)
next.put(rmId, rec)
state.migRecopy = next
try {
Map base = migPairs([migPairs: ((Map) parent.haiMigrationFacts(true)).pairs])
Map pairs = new LinkedHashMap(base)
Map p = pairs.get(rmId) instanceof Map ? new LinkedHashMap((Map) pairs.get(rmId)) : null
if (p?.containsKey('watch')) { p.remove('watch'); pairs.put(rmId, p); parent.haiMigrationRecord(pairs, null, null, base) }
} catch (Exception e) { log.warn "HAI Migration: the watch mark of ${rmId} was not cleared (${e.message})" }
}
void migMarkRecopy(List rows, boolean full) {
Map kept = state.migRecopy instanceof Map ? state.migRecopy : null
if (!kept) return
TimeZone tz = null
try { tz = location.timeZone } catch (Exception e) { tz = null }
Map left = [:]
rows.each { Object o ->
Map r = o
Map rec = kept.get(r.rmId as String)
if (rec == null) return
if (r.haiId == null || r.haiMissing == true) return
left.put(r.rmId as String, rec)
r.recopy = [at: rec.at, outcome: rec.outcome, why: rec.why]
r.recopyLine = migRecopyLine(rec, tz)
Map drift = ((List) (r.warnings ?: [])).find { ((Map) it).kind == 'drift' }
if (drift != null && rec.outcome in ['failed', 'edited'] && r.recopyLine) drift.message = (r.recopyLine + '.') as String
}
if (full && left.size() != kept.size()) state.migRecopy = left
}
Map migrationGatherState(Collection only = null, Map reads = null) {
boolean reuse = reads != null && reads.containsKey('decode')
long started = now()
Map tick = [at: started]
Map ms = new LinkedHashMap()
Closure lap = { String k -> long n = now(); ms.put(k, n - (tick.at as long)); tick.at = n }
state.migStep = 'the Rule Machine rule list'
List rmRows = []
String rmListWhy = null
if (reuse) { rmRows = reads.rmRows; rmListWhy = reads.rmListWhy as String }
else {
try { rmRows = schemaRmRuleRows(RMUtils.getRuleList('5.0')) }
catch (Exception e) {
rmRows = []
rmListWhy = (e.message ?: e.toString()) as String
log.warn "HAI Migration: Rule Machine's rule list could not be read (${rmListWhy})"
}
if (reads != null) { reads.rmRows = rmRows; reads.rmListWhy = rmListWhy }
}
lap('rule list')
state.migStep = 'HAI Engine'
Map facts = parent.haiMigrationFacts()
lap('Engine')
Map refused = migrationContractRefusal(facts)
if (refused != null) { state.migStep = null; return refused }
if (facts.appsComplete == true && facts.checked instanceof List) {
Set present = ((List) facts.checked).collect { it.toString() } as Set
rmRows = rmRows.findAll { Object r -> present.contains(((Map) r).id as String) }
}
Map pairs = migPairs([migPairs: facts.pairs])
List paused = (facts.paused ?: [])
List checked = facts.checked instanceof List ? facts.checked : paused
Map haiRules = (facts.haiRules ?: [:])
state.migStep = "Automation Map's summary decode"
Map decode = reuse ? reads.decode : migrationDecode(false)
lap('summary decode')
state.migStep = "Automation Map's detailed decode"
Map detail = reuse ? reads.detail : null
String detailWhy = reuse ? (String) reads.detailWhy : null
if (!reuse) {
try {
detail = migrationDecode(true)
} catch (Throwable t) {
detailWhy = ((t instanceof Error ? 'the hub stopped the read' : 'the read failed') +
(t.message ? ' (' + t.message + ')' : '')).toString()
log.warn "HAI Migration: ${detailWhy}"
}
}
lap('detail decode')
boolean amGone = false
if (!reuse && facts.appsComplete == true && facts.checked instanceof List) {
Map kept = migDecodeInstalled(decode, facts.checked)
amGone = decode != null && !kept.is(decode)
decode = kept
Map keptDetail = migDecodeInstalled(detail, facts.checked)
if (amGone || (detail != null && !keptDetail.is(detail))) {
detail = amGone ? decode : keptDetail
detailWhy = null
}
}
if (reuse) amGone = decode?.code == 'HAM_UNINSTALLED'
if (!reuse) {
boolean seen = decode != null && decode.ok != false && !amGone
Map amWho = seen ? [appId: ((Map) (decode?.instance ?: [:])).appId, version: decode?.sourceVersion] : null
String amKey = amWho == null ? '' : "${amWho.appId}|${amWho.version}".toString()
if (state.amSeenSent != seen || state.amWhoSent != amKey) {
try { parent.haiAutomationMapSeen(seen, amWho); state.amSeenSent = seen; state.amWhoSent = amKey } catch (Throwable t) { log.warn "HAI Migration: could not tell the Engine about Automation Map: ${t.message}" }
}
}
if (reads != null && !reuse) reads.putAll([decode: decode, detail: detail, detailWhy: detailWhy])
state.migStep = 'building the rows'
Map rowsMs = new LinkedHashMap()
long tv = now()
Set vocab = (Set) MIG_VOCAB.get('v')
if (vocab == null) {
try { vocab = rmVocabulary(); MIG_VOCAB.put('v', vocab) } catch (Throwable t) { vocab = null }
}
rowsMs.vocabulary = now() - tv
Map limits = new LinkedHashMap((Map) (facts.limits ?: [:]))
if (detail?.ok == true && detail.disabledDevices instanceof List) {
limits.disabled = (((List) limits.disabled ?: []) + ((List) detail.disabledDevices).collect { it.toString() }).unique()
}
Map st = migState(rmRows, paused, pairs, haiRules, decode, vocab, now(),
detail?.ok == true ? detail : null, facts.allowed, limits, checked,
facts.stopped instanceof List ? facts.stopped : [],
facts.disabled instanceof List ? facts.disabled : [], only, rowsMs)
lap('rows')
migMarkRefused((List) (st.rows ?: []), only == null)
migMarkEdited((List) (st.rows ?: []))
migMarkRecopy((List) (st.rows ?: []), only == null)
if (!reuse && detail?.ok == true && state.amAutoScan != (detail.autoScanEnabled == true)) state.amAutoScan = detail.autoScanEnabled == true
if (only == null && ((List) (st.rows ?: [])).any { Object ro -> Map r = ro
((List) (r.warnings ?: [])).any { ((Map) it).kind == 'drift' } && r.edited != true && !(((Map) (r.recopy ?: [:])).outcome in ['failed', 'edited']) }) {
runIn(2, 'migDriftNow', [overwrite: true])
}
Map shadows = state.shadow instanceof Map ? state.shadow : [:]
List stale = []
((List) (st.rows ?: [])).each { Object ro -> Map r = ro
Object s = r.haiId == null ? null : shadows.get(r.haiId as String)
if (s instanceof Map && r.phase == 'switched') { stale << (r.haiId as String); return }
if (s instanceof Map) r.shadow = s
}
if (only == null) {
Set live = ((List) (st.rows ?: [])).findAll { Object ro -> ((Map) ro).haiId != null && ((Map) ro).phase != 'switched' }.collect { ((Map) it).haiId as String } as Set
stale.addAll(shadows.keySet().findAll { Object k -> !live.contains(k as String) && !stale.contains(k as String) })
}
if (stale) haiShadowForget(stale)
st.drafted = facts.drafted instanceof List ? facts.drafted : []
st.draftWhy = facts.draftWhy instanceof Map ? facts.draftWhy : [:]
st.autoApprove = facts.autoApprove != false
st.environment = facts.environment
if (state.migJob instanceof Map) st.job = [state: ((Map) state.migJob).state, op: ((Map) state.migJob).op]
st.amAppId = ((Map) (decode?.instance ?: [:])).appId
Map am = [appId: st.amAppId, version: decode?.sourceVersion, rules: rmRows.size(), uninstalled: amGone]
state.assessAm = am
String assessWhy = migrationAssessUnavailable(am)
st.assess = [available: assessWhy == null, why: assessWhy, hint: migrationAssessOldHint(am), amVersion: am.version,
decodeWrittenAt: decode?.writtenAt, request: migrationAssessOutstanding()]
state.migStep = null
st.links = [engine: parent?.id == null ? null : "/installedapp/configure/${parent.id}".toString(),
devices: '/device/list',
map: st.amAppId == null ? null : "/installedapp/configure/${st.amAppId}".toString()]
st.planApproved = state.planApproved
st.source = [summary: [file: decode?.sourceFile, appVersion: decode?.sourceVersion, channel: decode?.sourceChannel,
scanAt: decode?.generatedAt, writtenAt: decode?.writtenAt],
detail : [file: detail?.sourceFile, appVersion: detail?.sourceVersion, channel: detail?.sourceChannel,
scanAt: detail?.generatedAt, writtenAt: detail?.writtenAt]]
if (detail?.sourceFile != null) {
((List) st.notes).add(Math.min(1, ((List) st.notes).size()),
("Read from ${detail.sourceFile}, written by Automation Map ${detail.sourceVersion ?: '(version not stated)'}" +
(detail.sourceChannel == null ? '' : ", ${detail.sourceChannel == 'dev' ? 'Dev' : 'production'} channel, chosen as the latest scan") + '.').toString())
}
if (detailWhy != null) {
((List) st.notes).add(1, ("HAI could not read Automation Map's detailed decode, so there are no " +
"readings of what each rule does: ${detailWhy}").toString())
}
if (rmListWhy != null) {
st.rmListError = rmListWhy
((List) st.notes).add(0, "Rule Machine's rule list could not be read (${rmListWhy}), so no Rule Machine rules are listed. This is not the same as having none: refresh the page, and if it persists, open Rule Machine to check it is installed and working.".toString())
}
if (facts.pausedWhy) {
((List) st.notes) << ("Whether each Rule Machine rule is paused could not be read: ${facts.pausedWhy}. " +
'Rules without a reading say not checked.').toString()
}
lap('finishing')
log.info migTimingLine(now() - started, ms, facts.timing instanceof Map ? facts.timing : null, rmRows.size(), only, reuse,
migRowsTiming(rowsMs, (ms.rows ?: 0L) as long))
((List) (facts.goneNotes instanceof List ? facts.goneNotes : [])).each { ((List) st.notes) << (it as String) }
return st
}
String migRowsTiming(Map t, long total) {
if (t == null || t.isEmpty()) return null
List parts = []
long known = 0L
Closure ms = { String k -> (t.get(k) ?: 0L) as long }
long a = ms('assess')
List inner = ['convert', 'conditions', 'coupling', 'fingerprint'].findAll { t.containsKey(it) }.collect { "${it} ${ms(it)}" }
parts << "assess ${a} for ${(t.get('assess rules') ?: 0)} rules${inner ? ' (' + inner.join(', ') + ')' : ''}".toString()
parts << "reused ${ms('reused')} for ${(t.get('reused rules') ?: 0)} rules".toString()
known += a + ms('reused')
['repair notes', 'ops', 'order', 'plan', 'vocabulary'].each { String k -> parts << "${k} ${ms(k)}".toString(); known += ms(k) }
parts << "other ${Math.max(0L, total - known)}".toString()
return parts.join(', ')
}
String migTimingLine(long total, Map ms, Map engine, int rules, Collection only, boolean reuse, String rows = null) {
String parts = ms.collect { k, v ->
String inner = k == 'Engine' && engine ? ' [' + engine.collect { a, b -> "${a} ${b}" }.join(', ') + ']' :
k == 'rows' && rows ? ' [' + rows + ']' : ''
"${k} ${v}${inner}"
}.join(', ')
String what = only != null ? "rows for ${only.size()} pressed rule${only.size() == 1 ? '' : 's'}${reuse ? ' (reads reused)' : ''}" : 'rule list'
return "HAI Migration: ${what} read in ${total} ms for ${rules} rules (${parts})".toString()
}
Map migRmStatus(Object rmId) {
Map got = null
httpGet([uri: "http://127.0.0.1:8080/installedapp/statusJson/${rmId}".toString(),
contentType: 'application/json', timeout: 10]) { resp ->
if (resp?.status == 200 && resp.data instanceof Map) got = resp.data
}
return got
}
Map migrationPlat(Map reads = null) {
Map statusSeen = [:]
return [
rmAction : { Map c ->
try { RMUtils.sendAction((List) c.ids, c.action as String, app.label, '5.0'); return [ok: true] }
catch (Exception e) { return [ok: false, message: e.message as String] }
},
haiRuleOp: { Map c -> parent.haiMigrationCall('haiRuleOp', c) },
keepDraft: { Map c -> parent.haiMigrationCall('keepDraft', c) },
activateStopped: { Map c ->
Map out = parent.haiMigrationCall('activateStopped', c)
return out?.refused instanceof Map
? [ok: false, code: out.code, message: migRefusalWords((Map) out.refused, out.doc), renames: out.renames]
: out
},
rmPausedNow: { Object rmId ->
Map st = migRmStatus(rmId)
statusSeen.clear()
if (st != null) statusSeen.put(rmId as String, st)
return st == null ? null : migRmPausedFrom(st)
},
rmPrivateBoolean: { Object rmId ->
Map st = statusSeen.get(rmId as String) ?: migRmStatus(rmId)
return st == null ? null : migPrivateBooleanFrom(st)
},
setBoolean: { Map c -> parent.haiMigrationCall('setBoolean', c) },
now : { Object unused -> now() },
pauseFor : { Object ms -> pauseExecution(ms as long) },
rebuildRule: { Map c ->
Map detail = reads?.detail
try {
if (detail == null) detail = migrationDecode(true)
} catch (Throwable t) {
return [ok: false, code: 'MIGRATION_NO_DETAIL',
message: ('HAI could not read what Automation Map holds for this rule just now' +
(t.message ? ': ' + t.message : '.')).toString()]
}
if (detail?.ok != true) {
return [ok: false, code: (detail?.code as String) ?: 'MIGRATION_NO_DETAIL',
message: (detail?.message as String) ?: 'Automation Map holds no detailed decode to copy from.']
}
Map dRule = hamRule(detail, c.rmId)
if (dRule == null) {
return [ok: false, code: 'MIGRATION_RULE_GONE',
message: 'Automation Map no longer holds this rule. It may have been deleted in Rule Machine.']
}
Map locals = null
try {
httpGet([uri: "http://127.0.0.1:8080/installedapp/statusJson/${rmBareId(dRule.id)}".toString(),
contentType: 'application/json', timeout: 10]) { resp ->
if (resp?.status == 200) locals = rmLocalVariablesFrom(resp.data)
}
} catch (Exception e) { locals = null }
String ownIp = null
try { ownIp = location.hub?.localIP as String } catch (Exception e) { ownIp = null }
Map made = rmDecodeTooOld(detail) ?: rmRebuild(dRule, (detail.rules ?: []), detail.hubVariables,
(c.upgrades instanceof List) ? c.upgrades : null, locals,
ownIp ? [ownIp] : [])
return made + [decodeSource: [channel: detail.sourceChannel, file: detail.sourceFile,
scanAt: detail.generatedAt, writtenAt: detail.writtenAt]]
},
importRule : { Map c -> parent.haiMigrationCall('importRule', c) }
]
}
@Field static final int LIMIT_PARALLEL_RUNS = 4
String jsonCanonicalise(Object value, Map defaults = [:]) {
StringBuilder out = new StringBuilder()
jsonWrite(value, out, defaults, '')
return out.toString()
}
String jsonHash(Object value, Map defaults = [:]) {
byte[] bytes = jsonCanonicalise(value, defaults).getBytes('UTF-8')
return MessageDigest.getInstance('SHA-256').digest(bytes).collect { String.format('%02x', it) }.join('')
}
boolean jsonSameSecret(Object a, Object b) {
if (!(a instanceof String) || !(b instanceof String)) return false
String x = (String) a, y = (String) b
if (x.isEmpty() || x.length() != y.length()) return false
int diff = 0
for (int i = 0; i < x.length(); i++) diff |= ((int) x.charAt(i)) ^ ((int) y.charAt(i))
return diff == 0
}
String jsonHmac(String key, String text) {
byte[] k = (key ?: '').getBytes('UTF-8')
if (k.length > 64) k = MessageDigest.getInstance('SHA-256').digest(k)
byte[] ipad = new byte[64]
byte[] opad = new byte[64]
for (int i = 0; i < 64; i++) {
int b = i < k.length ? (int) k[i] : 0
ipad[i] = (byte) (b ^ 0x36)
opad[i] = (byte) (b ^ 0x5c)
}
MessageDigest inner = MessageDigest.getInstance('SHA-256')
inner.update(ipad)
inner.update((text ?: '').getBytes('UTF-8'))
byte[] ih = inner.digest()
MessageDigest outer = MessageDigest.getInstance('SHA-256')
outer.update(opad)
outer.update(ih)
return outer.digest().collect { String.format('%02x', it) }.join('')
}
@Field static final long RT_SIG_WINDOW_MS = 120000L
@Field static final int RT_SIG_SEEN_CAP = 256
@Field static final String RT_SIG_FIELD = ',"sig":"'
Map rtSignedPayload(List keys, String name, Object value, Object data, long at, Map seen) {
if (!(data instanceof String)) return null
String d = (String) data
int cut = d.lastIndexOf(RT_SIG_FIELD)
if (cut < 1 || !d.endsWith('"}')) return null
String sig = d.substring(cut + RT_SIG_FIELD.length(), d.length() - 2)
String text = d.substring(0, cut) + '}'
String signed = "${name}|${value}|${text}".toString()
boolean good = false
for (Object k in (keys ?: [])) if (k instanceof String && !((String) k).isEmpty() && jsonSameSecret(jsonHmac((String) k, signed), sig)) good = true
if (!good) return null
Map body
try { body = new groovy.json.JsonSlurper().parseText(text) } catch (Exception e) { return null }
Object ts = body.ts
Object n = body.n
if (!(ts instanceof Number) || !(n instanceof String) || Math.abs(at - (ts as long)) > RT_SIG_WINDOW_MS) return null
if (seen != null) {
if (seen.containsKey(n)) return null
List old = seen.findAll { k, v -> !(v instanceof Number) || at - (v as long) > RT_SIG_WINDOW_MS }.collect { it.key }
old.each { seen.remove(it) }
while (seen.size() >= RT_SIG_SEEN_CAP) seen.remove(seen.keySet().iterator().next())
seen.put(n, ts as long)
}
return body
}
List jsonKeys(Object h, long at) {
if (!(h instanceof Map)) return []
List out = [((Map) h).k]
if (((Map) h).p != null && at - ((((Map) h).at ?: 0L) as long) <= RT_SIG_WINDOW_MS) out << ((Map) h).p
return out
}
Map jsonKeyTake(Object h, Object k, long at) {
if (!(k instanceof String) || ((String) k).isEmpty() || (h instanceof Map && ((Map) h).k == k)) return null
return [k: k, p: h instanceof Map ? ((Map) h).k : null, at: at]
}
void jsonWrite(Object value, StringBuilder out, Map defaults, String path) {
if (value instanceof Map) {
out.append('{')
List keys = new ArrayList(((Map) value).keySet())
Collections.sort(keys)
boolean first = true
keys.each { Object k ->
String key = (String) k
String childPath = path.isEmpty() ? key : (path + '.' + key)
Object child = ((Map) value).get(key)
if (defaults.containsKey(childPath) && defaults.get(childPath) == child) return
if (!first) out.append(',')
first = false
jsonWriteString(key, out)
out.append(':')
jsonWrite(child, out, defaults, childPath)
}
out.append('}')
return
}
if (value instanceof List) {
out.append('[')
boolean first = true
((List) value).each { Object child ->
if (!first) out.append(',')
first = false
jsonWrite(child, out, defaults, path)
}
out.append(']')
return
}
if (value instanceof String) { jsonWriteString((String) value, out); return }
if (value instanceof Boolean) { out.append(((Boolean) value) ? 'true' : 'false'); return }
if (value instanceof BigDecimal) { out.append(((BigDecimal) value).stripTrailingZeros().toPlainString()); return }
if (value instanceof Integer || value instanceof Long) { out.append(value.toString()); return }
throw new Exception('not canonicalisable: ' + (value == null ? 'null' : value.toString()))
}
void jsonWriteString(String value, StringBuilder out) {
out.append('"')
for (int i = 0; i < value.length(); i++) {
char c = value.charAt(i)
if (c == ('"' as char)) { out.append('\\"') }
else if (c == ('\\' as char)) { out.append('\\\\') }
else if (c == ('\b' as char)) { out.append('\\b') }
else if (c == ('\f' as char)) { out.append('\\f') }
else if (c == ('\n' as char)) { out.append('\\n') }
else if (c == ('\r' as char)) { out.append('\\r') }
else if (c == ('\t' as char)) { out.append('\\t') }
else if (c < 0x20) { out.append(String.format('\\u%04x', (int) c)) }
else { out.append(c) }
}
out.append('"')
}
@Field static final List TIME_CRON_MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC']
@Field static final List TIME_CRON_DAYS = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT']
Map timeCronParse(Object text) {
if (!(text instanceof String)) return [error: 'a periodic schedule needs a cron string']
List parts = ((String) text).trim().toUpperCase().split(/\s+/) as List
if (parts.size() < 6 || parts.size() > 7) return [error: 'a cron string has 6 or 7 fields: second minute hour day-of-month month day-of-week [year]']
Map out = [:]
List spec = [['sec', 0, 59, null, 'second'], ['min', 0, 59, null, 'minute'], ['hour', 0, 23, null, 'hour'], ['month', 1, 12, TIME_CRON_MONTHS, 'month']]
List idx = [0, 1, 2, 4]
for (int i = 0; i < 4; i++) {
Object f = timeCronField((String) parts[idx[i] as int], spec[i][1] as int, spec[i][2] as int, spec[i][3], 1)
if (f instanceof String) return [error: "${spec[i][4]}: ${f}".toString()]
out.put(spec[i][0], f)
}
if (parts.size() == 7) {
Object y = timeCronField((String) parts[6], 1970, 2199, null, 0)
if (y instanceof String) return [error: "year: ${y}".toString()]
out.year = y
}
String dom = parts[3] as String, dow = parts[5] as String
boolean domAny = dom in ['*', '?'], dowAny = dow in ['*', '?']
if (!domAny && !dowAny) return [error: 'choose days of the month or days of the week, not both (put ? in the other)']
if (!domAny) {
if (dom == 'L') out.dom = [last: 0]
else if (dom ==~ /L-\d{1,2}/) out.dom = [last: (dom.substring(2) as int)]
else if (dom == 'LW') out.dom = [lastWeekday: true]
else if (dom ==~ /\d{1,2}W/) {
int n = dom[0..-2] as int
if (n < 1 || n > 31) return [error: 'day of month: the day must be 1 to 31']
out.dom = [nearWeekday: n]
} else {
Object f = timeCronField(dom, 1, 31, null, 0)
if (f instanceof String) return [error: "day of month: ${f}".toString()]
out.dom = [days: f]
}
}
if (!dowAny) {
java.util.regex.Matcher nth = dow =~ /^([A-Z]{3}|\d)#([1-5])$/
java.util.regex.Matcher last = dow =~ /^([A-Z]{3}|\d)L$/
if (nth.matches() || last.matches()) {
java.util.regex.Matcher m = nth.matches() ? nth : last
Object d = timeCronField(m.group(1), 1, 7, TIME_CRON_DAYS, 1)
if (d instanceof String) return [error: "day of week: ${d}".toString()]
out.dow = nth.matches() ? [nth: (m.group(2) as int), day: ((List) d)[0]] : [lastOf: ((List) d)[0]]
} else {
Object f = timeCronField(dow, 1, 7, TIME_CRON_DAYS, 1)
if (f instanceof String) return [error: "day of week: ${f}".toString()]
out.dow = [days: f]
}
}
return out
}
Object timeCronField(String s, int lo, int hi, List names, int nameBase) {
if (s == '*' || s == '?') return (lo..hi).toList()
Set vals = [] as Set
for (String part : s.split(',')) {
java.util.regex.Matcher m = part =~ /^(\*|[A-Z0-9]+)(?:-([A-Z0-9]+))?(?:\/(\d+))?$/
if (!m.matches()) return "'${part}' is not understood".toString()
Integer a = m.group(1) == '*' ? lo : timeCronValue(m.group(1), names, nameBase)
Integer b = m.group(2) != null ? timeCronValue(m.group(2), names, nameBase) : (m.group(1) == '*' || m.group(3) != null ? hi : a)
int step = m.group(3) != null ? (m.group(3) as int) : 1
if (a == null || b == null) return "'${part}' is not understood".toString()
if (a < lo || b > hi || a > b) return "'${part}' is outside ${lo} to ${hi}".toString()
if (step < 1) return "'${part}' needs a step of at least 1".toString()
for (int v = a; v <= b; v += step) vals << v
}
return vals.toList().sort()
}
Integer timeCronValue(String s, List names, int nameBase) {
if (s ==~ /\d+/) return s as int
int i = names ? names.indexOf(s) : -1
return i < 0 ? null : i + nameBase
}
@Field static final Map EVERYDAY_WORDS = [
dark : [say: 'dark', group: 'light', attributes: ['illuminance'], op: 'below'],
dusk : [say: 'dusk or dawn', group: 'light', attributes: ['illuminance'], op: 'between'],
overcast: [say: 'overcast', group: 'light', attributes: ['illuminance'], op: 'between'],
bright : [say: 'bright daylight', group: 'light', attributes: ['illuminance'], op: 'atLeast'],
hot : [say: 'hot', group: 'weather', attributes: ['temperature'], op: 'atLeast'],
cold : [say: 'cold', group: 'weather', attributes: ['temperature'], op: 'atMost'],
windy : [say: 'windy', group: 'weather', attributes: ['windSpeed'], op: 'atLeast'],
raining : [say: 'raining', group: 'weather', attributes: ['condition_code', 'weather', 'condition_text'], op: 'matches',
pattern: '(?i)rain|drizzle|shower|thunder|tstorm'],
snowing : [say: 'snowing', group: 'weather', attributes: ['condition_code', 'weather', 'condition_text'], op: 'matches',
pattern: '(?i)snow|sleet|flurr'],
]
@Field static final List BUTTON_ACTIONS = ['pushed', 'held', 'doubleTapped', 'released']
@Field static final List HSM_ARM_OPS = ['armAway', 'armHome', 'armNight', 'disarm', 'disarmAll', 'armAll', 'armRules', 'disarmRules', 'cancelAlerts']
@Field static final List LOCATION_EVENTS = ['systemStart', 'severeLoad', 'zigbeeOff', 'zigbeeOn', 'zwaveCrashed', 'sunrise', 'sunset', 'sunriseTime', 'sunsetTime', 'lowMemory']
@Field static final List HUB_POWER_TYPES = ['hubReboot', 'hubShutdown']
@Field static final Map CATALOGUE = { Map dflt, Map diffs ->
Map out = [:]
diffs.each { k, v -> Map e = new LinkedHashMap(dflt); e.putAll((Map) v); out.put(k, e) }
out
}([args: [], shape: 'absolute', contextual: false, reads: [], ack: 'attribute', emits: true, repeat: 'noChange', retry: false, risk: 'none'], [
'on': [writes: ['switch'], requires: ['Switch'], retry: true],
'off': [writes: ['switch'], requires: ['Switch'], retry: true],
'toggle': [shape: 'toggling', contextual: true, writes: ['switch'], reads: ['switch'], requires: ['Switch'], repeat: 'inverts'],
'setLevel': [args: [[type: 'number', min: 0, max: 100, required: true], [type: 'number', min: 0, max: 3600, required: false]], writes: ['level', 'switch'], requires: ['SwitchLevel'], repeat: 'restartsRamp', retry: true],
'setColorTemperature': [args: [[type: 'integer', min: 1000, max: 30000, required: true], [type: 'number', min: 0, max: 100, required: false], [type: 'number', min: 0, max: 3600, required: false]], writes: ['colorTemperature'], requires: ['ColorTemperature'], retry: true],
'lock': [writes: ['lock'], requires: ['Lock'], risk: 'access'],
'unlock': [writes: ['lock'], requires: ['Lock'], risk: 'access'],
'open': [writes: ['door'], requires: ['GarageDoorControl'], risk: 'motion'],
'close': [writes: ['door'], requires: ['GarageDoorControl'], risk: 'motion'],
'siren': [writes: ['alarm'], requires: ['Alarm'], risk: 'alarm'],
'alarmOff': [writes: ['alarm'], requires: ['Alarm'], risk: 'alarm'],
'strobe': [writes: ['alarm'], requires: ['Alarm'], risk: 'alarm'],
'both': [writes: ['alarm'], requires: ['Alarm'], risk: 'alarm'],
'push': [args: [[type: 'integer', min: 1, max: 100, required: true]], shape: 'none', contextual: true, writes: [], requires: ['PushableButton'], ack: 'none', repeat: 'repeats'],
'hold': [args: [[type: 'integer', min: 1, max: 100, required: true]], shape: 'none', contextual: true, writes: [], requires: ['HoldableButton'], ack: 'none', repeat: 'repeats'],
'doubleTap': [args: [[type: 'integer', min: 1, max: 100, required: true]], shape: 'none', contextual: true, writes: [], requires: ['DoubleTapableButton'], ack: 'none', repeat: 'repeats'],
'release': [args: [[type: 'integer', min: 1, max: 100, required: true]], shape: 'none', contextual: true, writes: [], requires: ['ReleasableButton'], ack: 'none', repeat: 'repeats'],
'deviceNotification': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: ['Notification'], ack: 'none', emits: false, repeat: 'repeats'],
'refresh': [shape: 'none', writes: [], requires: ['Refresh'], ack: 'none', repeat: 'repeats'],
'speak': [args: [[type: 'string', maxChars: 1024, required: true], [type: 'integer', min: 0, max: 100, required: false]], shape: 'none', writes: [], requires: ['SpeechSynthesis'], ack: 'none', emits: false, repeat: 'repeats'],
'setVolume': [args: [[type: 'integer', min: 0, max: 100, required: true]], writes: ['volume'], requires: ['AudioVolume'], retry: true],
'initialize': [shape: 'none', writes: [], requires: ['Initialize'], ack: 'none', emits: false, repeat: 'repeats'],
'mute': [writes: ['mute'], requires: ['AudioVolume'], retry: true],
'unmute': [writes: ['mute'], requires: ['AudioVolume'], retry: true],
'beep': [shape: 'none', writes: [], requires: ['Tone'], ack: 'none', emits: false, repeat: 'repeats'],
'playSound': [args: [[type: 'integer', min: 1, max: 100, required: true]], shape: 'none', writes: [], requires: ['Chime'], ack: 'none', emits: false, repeat: 'repeats'],
'setColor': [args: [[type: 'number', min: 0, max: 100, required: true], [type: 'number', min: 0, max: 100, required: true], [type: 'number', min: 0, max: 100, required: false]], writes: ['hue', 'saturation'], requires: ['ColorControl'], retry: true],
'toggleColorTemperature': [args: [[type: 'integer', min: 1000, max: 30000, required: true], [type: 'number', min: 0, max: 100, required: false]], shape: 'toggling', contextual: true, writes: ['colorTemperature', 'switch'], reads: ['switch'], requires: ['Switch', 'ColorTemperature'], repeat: 'inverts'],
'toggleColor': [args: [[type: 'number', min: 0, max: 100, required: true], [type: 'number', min: 0, max: 100, required: true], [type: 'number', min: 0, max: 100, required: false]], shape: 'toggling', contextual: true, writes: ['hue', 'saturation', 'switch'], reads: ['switch'], requires: ['Switch', 'ColorControl'], repeat: 'inverts'],
'flash': [args: [[type: 'integer', min: 100, max: 10000, required: false]], shape: 'none', writes: [], requires: [], mustOffer: true, ack: 'none', repeat: 'repeats'],
'adjustLevel': [args: [[type: 'number', min: -100, max: 100, required: true], [type: 'number', min: 0, max: 3600, required: false]], shape: 'relative', contextual: true, writes: ['level', 'switch'], reads: ['level'], requires: ['SwitchLevel'], repeat: 'repeats'],
'toggleLevel': [args: [[type: 'number', min: 1, max: 100, required: true]], shape: 'toggling', contextual: true, writes: ['level', 'switch'], reads: ['switch'], requires: ['Switch', 'SwitchLevel'], repeat: 'inverts'],
'startLevelChange': [args: [[type: 'string', values: ['up', 'down'], required: true]], shape: 'none', writes: [], requires: ['ChangeLevel'], ack: 'none', repeat: 'repeats'],
'stopLevelChange': [shape: 'none', writes: [], requires: ['ChangeLevel'], ack: 'none', repeat: 'repeats'],
'openShade': [writes: ['windowShade'], requires: ['WindowShade'], retry: true],
'closeShade': [writes: ['windowShade'], requires: ['WindowShade'], retry: true],
'setPosition': [args: [[type: 'integer', min: 0, max: 100, required: true]], writes: ['position'], requires: ['WindowShade'], retry: true],
'stopPositionChange': [shape: 'none', writes: [], requires: ['WindowShade'], ack: 'none', repeat: 'repeats'],
'openValve': [writes: ['valve'], requires: ['Valve'], retry: true],
'closeValve': [writes: ['valve'], requires: ['Valve'], retry: true],
'setSpeed': [args: [[type: 'string', values: ['low', 'medium-low', 'medium', 'medium-high', 'high', 'on', 'off', 'auto'], required: true]], writes: ['speed'], requires: ['FanControl'], retry: true],
'cycleSpeed': [shape: 'toggling', contextual: true, writes: ['speed'], reads: ['speed'], requires: ['FanControl'], ack: 'none', repeat: 'repeats'],
'setHeatingSetpoint': [args: [[type: 'number', min: 0, max: 120, required: true]], writes: ['heatingSetpoint'], requires: ['Thermostat'], retry: true],
'setCoolingSetpoint': [args: [[type: 'number', min: 0, max: 120, required: true]], writes: ['coolingSetpoint'], requires: ['Thermostat'], retry: true],
'adjustHeatingSetpoint': [args: [[type: 'number', min: -20, max: 20, required: true]], shape: 'relative', contextual: true, writes: ['heatingSetpoint'], reads: ['heatingSetpoint'], requires: ['Thermostat'], repeat: 'repeats'],
'adjustCoolingSetpoint': [args: [[type: 'number', min: -20, max: 20, required: true]], shape: 'relative', contextual: true, writes: ['coolingSetpoint'], reads: ['coolingSetpoint'], requires: ['Thermostat'], repeat: 'repeats'],
'setThermostatMode': [args: [[type: 'string', values: ['auto', 'off', 'heat', 'emergency heat', 'cool'], required: true]], writes: ['thermostatMode'], requires: ['Thermostat'], retry: true],
'setThermostatFanMode': [args: [[type: 'string', values: ['auto', 'on', 'circulate'], required: true]], writes: ['thermostatFanMode'], requires: ['Thermostat'], retry: true],
'play': [writes: ['status'], requires: ['MusicPlayer']],
'pause': [writes: ['status'], requires: ['MusicPlayer']],
'stop': [writes: ['status'], requires: ['MusicPlayer']],
'nextTrack': [shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', repeat: 'repeats'],
'previousTrack': [shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', repeat: 'repeats'],
'playTrack': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: [], mustOffer: true, ack: 'none', repeat: 'repeats'],
'restoreTrack': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', repeat: 'repeats'],
'resumeTrack': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', repeat: 'repeats'],
'playText': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', emits: false, repeat: 'repeats'],
'volumeUp': [shape: 'none', writes: [], requires: ['AudioVolume'], ack: 'none', repeat: 'repeats'],
'volumeDown': [shape: 'none', writes: [], requires: ['AudioVolume'], ack: 'none', repeat: 'repeats'],
'togglePlay': [shape: 'toggling', contextual: true, writes: ['status'], reads: ['status'], requires: ['MusicPlayer'], repeat: 'inverts'],
'toggleMute': [shape: 'toggling', contextual: true, writes: ['mute'], reads: ['mute'], requires: ['AudioVolume'], repeat: 'inverts'],
'setTrack': [args: [[type: 'string', maxChars: 1024, required: true]], shape: 'none', writes: [], requires: ['MusicPlayer'], ack: 'none', repeat: 'repeats'],
'poll': [shape: 'none', writes: [], requires: ['Polling'], ack: 'none', repeat: 'repeats'],
])
Map schemaOperation(String command) { return CATALOGUE.get(command) }
@Field static final String HUB_VARIABLE_PREFIX = 'hv:'
@Field static final String RULE_VARIABLE_PREFIX = 'rv:'
@Field static final String PRIVATE_BOOLEAN_ID = 'rv:privateBoolean'
List schemaRmRuleRows(Object list) {
List out = []
if (!(list instanceof List)) return out
((List) list).each { Object e ->
if (e instanceof Map) ((Map) e).each { Object k, Object v -> if (k != null) out << [id: k.toString(), name: (v ?: k).toString()] }
}
return out.sort { a, b -> (a.name as String) <=> (b.name as String) }
}
@Field static final Map HUB_VARIABLE_TYPES = [integer: 'number', bigdecimal: 'number', boolean: 'boolean',
string: 'string', datetime: 'datetime']
String schemaUrlHost(Object url) {
java.util.regex.Matcher m = ((url ?: '') as String) =~ /^(?i)https?:\/\/(?:[^@\/?#]*@)?(\[[0-9a-fA-F:.]+\]|[^:\/?#]+)(?::\d{1,5})?(?:[\/?#].*)?$/
return m.matches() ? m.group(1).toLowerCase() : null
}
boolean schemaHubMaintenance(Object url) {
return url instanceof String && (url =~ /(?i)^https?:\/\/[^\/]+\/hub\/[^?#]*(reboot|shutdown|restart|update|restore|reset|backup|delete)/).find()
}
String schemaHubPowerOf(Object url) {
java.util.regex.Matcher m = ((url ?: '') as String) =~ /(?i)^https?:\/\/[^\/?#]+\/hub\/(reboot|restart|shutdown)\/?(?:[?#].*)?$/
if (!m.matches()) return null
return m.group(1).toLowerCase() == 'shutdown' ? 'hubShutdown' : 'hubReboot'
}
boolean schemaHubSelfHost(Object host) {
String h = ((host ?: '') as String).trim().toLowerCase()
if (h.startsWith('[') && h.endsWith(']')) h = h.substring(1, h.length() - 1)
if (h.endsWith('.')) h = h.substring(0, h.length() - 1)
if (h.isEmpty()) return false
if (h == 'localhost' || h.endsWith('.localhost')) return true
if (h.contains(':')) {
if (h.startsWith('::ffff:')) return schemaHubSelfHost(h.substring(7))
return h ==~ /[0:]*:[0:]*1?/
}
if (!(h ==~ /(0x[0-9a-f]+|[0-9]+)(\.(0x[0-9a-f]+|[0-9]+)){0,3}/)) return false
List parts
try {
parts = h.tokenize('.').collect { String x ->
x.startsWith('0x') ? new BigInteger(x.substring(2) ?: '0', 16) : (x.length() > 1 && x.startsWith('0') ? new BigInteger(x, 8) : new BigInteger(x))
}
} catch (NumberFormatException e) { return false }
BigInteger first = (BigInteger) parts[0]
if (parts.size() == 1) return first.shiftRight(24) == 127G || first == 0G
return first == 127G || (first == 0G && parts.every { it == 0G })
}
boolean schemaHubOwnHost(Object host, Collection own) {
if (schemaHubSelfHost(host)) return true
if (own == null || own.isEmpty()) return false
String h = ((host ?: '') as String).trim().toLowerCase()
if (h.startsWith('[') && h.endsWith(']')) h = h.substring(1, h.length() - 1)
if (h.startsWith('::ffff:')) h = h.substring(7)
if (h.endsWith('.')) h = h.substring(0, h.length() - 1)
if (h.isEmpty()) return false
String mine = schemaIpv4Dotted(h) ?: h
return own.any { Object o ->
String a = ((o ?: '') as String).trim().toLowerCase()
a && (a == h || (schemaIpv4Dotted(a) ?: a) == mine)
}
}
String schemaIpv4Dotted(String h) {
if (h == null || !(h ==~ /(0x[0-9a-f]+|[0-9]+)(\.(0x[0-9a-f]+|[0-9]+)){0,3}/)) return null
List parts
try {
parts = h.tokenize('.').collect { String x ->
x.startsWith('0x') ? new BigInteger(x.substring(2) ?: '0', 16) : (x.length() > 1 && x.startsWith('0') ? new BigInteger(x, 8) : new BigInteger(x))
}
} catch (NumberFormatException e) { return null }
BigInteger last = (BigInteger) parts[-1]
List head = parts.size() > 1 ? parts[0..-2] : []
if (head.any { ((BigInteger) it) > 255G }) return null
int rest = 4 - head.size()
if (last >= 256G.pow(rest)) return null
List bytes = head.collect { (it as BigInteger).intValue() }
List tail = []
BigInteger v = last
rest.times { tail.add(0, v.mod(256G).intValue()); v = v.divide(256G) }
return (bytes + tail).join('.')
}
@Field static final Map BUTTON_CAPABILITY = [pushed: 'PushableButton', held: 'HoldableButton',
doubleTapped: 'DoubleTapableButton', released: 'ReleasableButton']
List coreModeNames(Map doc, Map node) {
Map refs = (doc?.refs ?: [:])
List keys = node?.refs instanceof List ? node.refs : (node?.ref != null ? [node.ref] : [])
List out = []
keys.each { Object k ->
Map ref = refs.get(k)
if (ref?.name != null) out << (ref.name as String)
}
if (node?.value instanceof String) out << (node.value as String)
return out.unique()
}
@Field static final String SHADOW_DONE_EVENT = 'haiShadowDone'
String rtBareId(Object id) {
String s = id == null ? '' : id.toString()
return s.startsWith('dev:') ? s.substring(4) : s
}
@Field static final Map RENDER_OPS = [
is: 'is', isNot: 'is not', above: 'is above', below: 'is below',
atLeast: 'is at least', atMost: 'is at most', contains: 'contains', isEmpty: 'is empty', between: 'is between', notBetween: 'is not between',
]
@Field static final Map RENDER_UNITS = [temperature: '°', heatingSetpoint: '°', coolingSetpoint: '°', thermostatSetpoint: '°',
level: '%', humidity: '%', battery: '%', saturation: '%', position: '%', volume: '%',
illuminance: ' lux', power: ' W', energy: ' kWh', colorTemperature: ' K', voltage: ' V', current: ' A', carbonDioxide: ' ppm']
@Field static final Map RENDER_VALUE_WORDS = [presence: ['not present': 'away'], acceleration: [active: 'moving', inactive: 'still']]
String rUnitSaid(Object attribute, Object v) {
boolean number = v instanceof Number || (v instanceof String && ((String) v) ==~ /-?\d+(\.\d+)?/)
return "${v}${number ? (RENDER_UNITS[attribute as String] ?: '') : ''}".toString()
}
String rValueSaid(Object attribute, Object v) {
Object w = ((Map) (RENDER_VALUE_WORDS[attribute as String] ?: [:])).get(v as String)
return (w ?: v) as String
}
String rCompareValue(Map doc, Map c) {
if (c.op == 'isEmpty') return ''
Object v = c.value
if (v instanceof Map) {
Map m = v
String off = m.offset == null ? '' : " ${(m.offset as BigDecimal) < 0 ? 'minus' : 'plus'} ${(m.offset as BigDecimal).abs()}".toString()
return ' ' + (m.attribute ? "the ${rAttr(m.attribute)} of ${rName(doc, m.ref)}".toString() : rName(doc, m.ref)) + off
}
if (v instanceof List && ((List) v).size() == 2) return " ${((List) v)[0]} and ${rUnitSaid(c.attribute, ((List) v)[1])}".toString()
return " ${rUnitSaid(c.attribute, v)}".toString()
}
String rName(Map doc, Object key) {
Map ref = ((Map) (doc.refs ?: [:])).get(key)
if (key == null) return '(no device chosen)'
if (ref == null) return "[unknown ${key}]".toString()
if (ref.kind == 'eventDevice') return 'the device that fired the trigger'
if (ref.kind == 'variable' && ref.id == PRIVATE_BOOLEAN_ID) return 'Private Boolean'
return (ref.name ?: key) as String
}
String rList(List names, String conj) {
return names.isEmpty() ? '' : names.size() == 1 ? names[0] as String : names[0..-2].join(', ') + " ${conj} " + names[-1]
}
String rAttr(Object a) { return a == null ? '' : (a as String).replaceAll(/([a-z0-9])([A-Z])/, '$1 $2').toLowerCase().replaceAll(/\bcolor\b/, 'colour') }
@Field static final List RENDER_SELF_VALUES = ['switch', 'motion', 'contact', 'presence', 'lock', 'door', 'water', 'acceleration',
'valve', 'smoke', 'carbonMonoxide', 'shock', 'sleeping', 'mute', 'windowShade', 'tamper', 'sound']
@Field static final Map RENDER_TRIGGER_VERBS = [
'switch': [on: ['turns on', 'turn on'], off: ['turns off', 'turn off']],
contact: [open: ['opens', 'open'], closed: ['closes', 'close']],
presence: [present: ['arrives', 'arrive'], 'not present': ['leaves', 'leave']],
acceleration: [active: ['starts moving', 'start moving'], inactive: ['stops moving', 'stop moving']],
motion: [active: ['detects motion', 'detect motion'], inactive: ['stops detecting motion', 'stop detecting motion']],
lock: [locked: ['locks', 'lock'], unlocked: ['unlocks', 'unlock']],
water: [wet: ['detects water', 'detect water'], dry: ['dries', 'dry']],
smoke: [detected: ['detects smoke', 'detect smoke'], clear: ['clears', 'clear']]]
@Field static final Map RENDER_STATE_VERBS = [motion: [active: ['detects motion', 'detect motion'], inactive: ['detects no motion', 'detect no motion']]]
String rTriggerVerb(Object attribute, Object v, boolean many) {
List w = ((Map) (RENDER_TRIGGER_VERBS[attribute as String] ?: [:])).get(v as String)
return w == null ? null : (w[many ? 1 : 0] as String)
}
String rStays(Map doc, Map c, Object seconds) {
String len = rSeconds(seconds)
if (c != null && c.type == 'deviceAttribute' && c.ref != null && !(c.refs instanceof List && !((List) c.refs).isEmpty()) &&
c.attribute in RENDER_SELF_VALUES && (c.op ?: 'is') == 'is' && c.containsKey('value') && !(c.value instanceof Map) &&
RENDER_STATE_VERBS[c.attribute as String] == null && c.freshSeconds == null)
return "${rName(doc, c.ref)} stays ${rValueSaid(c.attribute, c.value)} ${len}".toString()
return "${rUnbracketed(renderCondition(doc, c))} for ${len}".toString()
}
String rWhoMany(List names, boolean all) {
if (names.size() == 2) return all ? "both ${names[0]} and ${names[1]}".toString() : "${names[0]} or ${names[1]}".toString()
return "${all ? 'all of' : 'any of'} ${rList(names, all ? 'and' : 'or')}".toString()
}
@Field static final Map RENDER_NOT_OPS = [
is: 'is not', isNot: 'is', above: 'is not above', below: 'is not below', atLeast: 'is not at least', atMost: 'is not at most',
contains: 'does not contain', matches: 'does not match', isEmpty: 'is not empty', between: 'is not between', notBetween: 'is between',
]
@Field static final Map RENDER_LOCATION_EVENTS = [systemStart: 'a start-up', severeLoad: 'a severe load', zigbeeOff: 'Zigbee going off',
zigbeeOn: 'Zigbee coming on', zwaveCrashed: 'a Z-Wave crash', sunrise: 'sunrise', sunset: 'sunset', sunriseTime: 'a new sunrise time',
sunsetTime: 'a new sunset time', lowMemory: 'low memory']
String rArticle(String w) { return (w ?: '') ==~ /(?i)^[aeiou].*/ ? 'an' : 'a' }
String rWhose(Map doc, Object key, Object attribute) {
Map ref = ((Map) (doc.refs ?: [:])).get(key)
if (attribute == null) return "${rName(doc, key)} (no reading chosen)".toString()
if (ref?.kind == 'eventDevice') return "the ${rAttr(attribute)} of ${rName(doc, key)}".toString()
return "${rName(doc, key)}'s ${rAttr(attribute)}".toString()
}
String rSeconds(Object s) {
long n = (s as long)
if (n % 3600 == 0 && n >= 3600) return "${n / 3600} h".toString()
if (n % 60 == 0 && n >= 60) return "${n / 60} min".toString()
return "${n} s".toString()
}
String rTimeSpec(Object spec, Object offset, Map doc = null) {
String s = spec instanceof Map ? "the time in ${rName(doc, ((Map) spec).ref)}".toString() : spec as String
if (offset instanceof Map) return "${s}, moved by ${rName(doc, ((Map) offset).ref)} minutes".toString()
if (s != 'sunrise' && s != 'sunset' && !(spec instanceof Map)) return s
long off = offset == null ? 0L : (offset as long)
if (off == 0L) return s
return "${Math.abs(off)} min ${off < 0 ? 'before' : 'after'} ${s}".toString()
}
@Field static final List RENDER_CRON_DAYS = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday']
@Field static final Map RENDER_DAYS = [mon: 'Monday', tue: 'Tuesday', wed: 'Wednesday', thu: 'Thursday', fri: 'Friday', sat: 'Saturday', sun: 'Sunday']
String rCron(Object cron) {
Map c = timeCronParse(cron)
if (c.error) return 'not a valid schedule'
List f = ((String) cron).trim().toUpperCase().split(/\s+/) as List
Closure step = { String x, String one, String many ->
if (x == '*') return "every ${one}".toString()
java.util.regex.Matcher m = x =~ /^(\*|0)\/(\d+)$/
return m.matches() ? "every ${m.group(2)} ${many}".toString() : null
}
String when
if (f[0] ==~ /\d+/ && f[1] ==~ /\d+/ && f[2] ==~ /\d+/) {
when = 'at ' + String.format('%02d:%02d', f[2] as int, f[1] as int) + (f[0] == '0' ? '' : String.format(':%02d', f[0] as int))
} else {
List p = []
if (f[0] != '0') p << (step(f[0], 'second', 'seconds') ?: "at second ${f[0]}")
if (f[1] != '*' || f[0] == '0') p << (step(f[1], 'minute', 'minutes') ?: "at minute ${f[1]}")
if (f[2] != '*') p << (step(f[2], 'hour', 'hours') ?: "in hour ${f[2]}")
when = p.join(', ')
}
List ord = ['', 'first', 'second', 'third', 'fourth', 'fifth']
String day = ''
Map dom = c.dom, dow = c.dow
if (dom?.days) day = " on day ${f[3]} of the month"
else if (dom?.last != null) day = dom.last == 0 ? ' on the last day of the month' : " ${dom.last} days before the end of the month"
else if (dom?.lastWeekday) day = ' on the last weekday of the month'
else if (dom?.nearWeekday) day = " on the weekday nearest day ${dom.nearWeekday}"
else if (dow?.days) day = ' on ' + rList(((List) dow.days).collect { RENDER_CRON_DAYS[(it as int) - 1] }, 'and')
else if (dow?.nth) day = " on the ${ord[dow.nth as int]} ${RENDER_CRON_DAYS[(dow.day as int) - 1]} of the month"
else if (dow?.lastOf) day = " on the last ${RENDER_CRON_DAYS[(dow.lastOf as int) - 1]} of the month"
String mon = f[4] in ['*', '?'] ? '' : " in ${rList(((List) c.month).collect { RENDER_MONTHS[(it as int) - 1] }, 'and')}"
String yr = f.size() > 6 && f[6] != '*' ? " in ${f[6]}" : ''
return "${when}${day}${mon}${yr}".toString()
}
String renderTrigger(Map doc, Map t) {
if (t.condition != null) {
Map bare = new LinkedHashMap(t); bare.remove('condition')
return "${renderTrigger(doc, bare)}, if ${rUnbracketed(renderCondition(doc, (Map) t.condition))}".toString()
}
return rTriggerWords(doc, t) + rNowBracket(doc, t)
}
String rTriggerWords(Map doc, Map t) {
switch (t.kind) {
case 'deviceAttribute':
String who = rName(doc, t.ref)
String disc = ''
if (t.eventType != null) disc += " (${t.eventType} events only)"
boolean plain = t.op == null || t.op == 'is'
if (plain && t.containsKey('value') && !(t.value instanceof Map)) {
String v = t.value as String
String verb = rTriggerVerb(t.attribute, v, false)
if (verb != null) return "${who} ${verb}${disc}".toString()
return "${rWhose(doc, t.ref, t.attribute)} changes to ${rUnitSaid(t.attribute, v)}${disc}".toString()
}
if (!plain) return "${rWhose(doc, t.ref, t.attribute)} changes to a value that ${RENDER_OPS[t.op] ?: t.op}${rCompareValue(doc, t)}${disc}".toString()
if (t.containsKey('value')) return "${rWhose(doc, t.ref, t.attribute)} changes to${rCompareValue(doc, t)}${disc}".toString()
return "${rWhose(doc, t.ref, t.attribute)} changes${disc}".toString()
case 'threshold':
String dir = [above: 'rises above', below: 'falls below', atLeast: 'reaches', atMost: 'drops to'].get(t.op) ?: 'crosses'
return "${rWhose(doc, t.ref, t.attribute)} ${dir} ${rUnitSaid(t.attribute, t.value)}".toString()
case 'duration':
return rStays(doc, t.predicate, t.seconds)
case 'button':
String verb = [pushed: 'pushed', held: 'held', doubleTapped: 'double-tapped', released: 'released']
.get(t.action ?: 'pushed') ?: (t.action as String)
return "button ${t.number} on ${rName(doc, t.ref)} is ${verb}".toString()
case 'schedule':
String on = t.date ? ((t.date as String).size() == 5 ? " every year on ${rDateSaid(t.date as String, false)}" : " on ${rDateSaid(t.date as String)}") :
(t.days ? " on ${rList(((List) t.days).collect { RENDER_DAYS[it] ?: it }, 'and')}" : '')
return "it is ${rTimeSpec(t.at, t.offsetMinutes, doc)}${on}".toString()
case 'periodic':
String cronSaid = rCron(t.cron)
return cronSaid == 'not a valid schedule' ? "the schedule ${t.cron} comes round (not a valid schedule)".toString()
: "the schedule comes round ${cronSaid} (${t.cron})".toString()
case 'mode':
return t.to ? "the mode changes to ${((List) t.to).join(' or ')}".toString() : 'the mode changes'
case 'hubVariable':
return "${rName(doc, t.ref)} changes".toString()
case 'ruleInvocation':
return 'another rule runs this one'
case 'endpoint':
return "its end point is called"
case 'rulePaused':
return "the rule ${rName(doc, t.ref)} is ${t.value == false ? 'resumed' : 'paused'}".toString()
case 'hsmStatus':
return t.to ? "HSM's status changes to ${rHsmSaid((List) t.to)}".toString() : "HSM's status changes"
case 'hsmAlert':
if (!t.alerts) return 'HSM raises any alert'
String alerts = rList((List) t.alerts, 'or')
return "HSM raises ${rArticle(alerts)} ${alerts} alert".toString()
case 'locationEvent':
return "the hub reports ${rList(((List) (t.events ?: [])).collect { RENDER_LOCATION_EVENTS[it] ?: it }, 'or')}".toString()
}
return "[unrecognised trigger ${t.kind}]".toString()
}
String rBracketed(String s) {
if (s.startsWith('(') && s.endsWith(')')) {
int depth = 0
boolean whole = true
for (int i = 0; i < s.length(); i++) {
char ch = s.charAt(i)
if (ch == (char) '(') depth++
else if (ch == (char) ')') depth--
if (depth == 0 && i < s.length() - 1) { whole = false; break }
}
if (whole) return s
}
return "(${s})".toString()
}
String rUnbracketed(String s) {
return s != null && s.length() > 1 && rBracketed(s) == s ? s.substring(1, s.length() - 1) : s
}
String rCountLead(Map c) {
Object min = c.min
Object max = c.max
if (max == null) return "at least ${min} of these ${min == 1 ? 'is' : 'are'} true".toString()
if (min == 1 && max == 1) return 'exactly one of these is true'
if (min == max) return "exactly ${min} of these are true".toString()
return "from ${min} to ${max} of these are true".toString()
}
String renderCondition(Map doc, Map c) { return rCondition(doc, c, false) }
String rNot(Map doc, Map inner) {
if (inner == null) return 'never'
if (inner.type == 'not') return rCondition(doc, inner.of, false)
if ((inner.type == 'all' || inner.type == 'any') && inner.of instanceof List) {
List parts = ((List) inner.of).collect { renderCondition(doc, it) }
if (parts.size() == 1) return rNot(doc, ((List) inner.of)[0])
if (!parts.isEmpty()) return "(${inner.type == 'all' ? 'not all of these are true' : 'none of these is true'}: ${parts.join('; ')})".toString()
}
String said = rCondition(doc, inner, true)
return said != null ? said : "(it is not the case that ${renderCondition(doc, inner)})".toString()
}
String rCondition(Map doc, Map c, boolean neg) {
if (c == null) return neg ? null : 'always'
switch (c.type) {
case 'all':
if (neg) return null
List parts = ((List) (c.of ?: [])).collect { renderCondition(doc, it) }
if (parts.isEmpty()) return 'always'
return parts.size() == 1 ? parts[0] : "(${parts.join(' and ')})".toString()
case 'any':
if (neg) return null
List parts = ((List) (c.of ?: [])).collect { renderCondition(doc, it) }
if (parts.isEmpty()) return 'never'
return parts.size() == 1 ? parts[0] : "(${parts.join(' or ')})".toString()
case 'not':
return neg ? renderCondition(doc, c.of) : rNot(doc, c.of)
case 'xor':
if (neg) return null
List xs = ((List) (c.of ?: [])).collect { renderCondition(doc, it) }
return xs.size() == 2 ? "(either ${xs[0]} or ${xs[1]}, not both)".toString() : "(an odd number of: ${xs.join('; ')})".toString()
case 'count':
if (neg) return null
List cs = ((List) (c.of ?: [])).collect { renderCondition(doc, it) }
return "(${rCountLead(c)}: ${cs.join('; ')})".toString()
case 'timeSince':
boolean below = (c.op == 'below') != neg
String did = rSinceVerb(doc, c)
if (did != null) return "${did} ${below ? 'less than' : 'more than'} ${rSeconds(c.seconds)} ago${rNowBracket(doc, c)}".toString()
return "${rSinceWhat(doc, c)} ${below ? 'less than' : 'at least'} ${rSeconds(c.seconds)} ago${rNowBracket(doc, c)}".toString()
case 'dayOfWeek':
return "it is ${neg ? 'not ' : ''}${rList(((List) (c.days ?: [])).collect { RENDER_DAYS[it] ?: it }, 'or')}${rNowBracket(doc, c)}".toString()
case 'dateRange':
return rDateRangeSaid(doc, c, neg)
case 'deviceAttribute':
return rDeviceCondition(doc, c, neg)
case 'variable':
String vop = neg ? RENDER_NOT_OPS[c.op ?: 'is'] : RENDER_OPS[c.op ?: 'is']
if (neg && vop == null) return null
String vv = c.value instanceof String && c.op != 'isEmpty' ? " \"${c.value}\"".toString() : rCompareValue(doc, c)
return "${rName(doc, c.ref)} ${vop ?: c.op}${vv}${rNowBracket(doc, c)}".toString()
case 'mode':
List names = coreModeNames(doc, c)
String is = neg ? 'is not' : 'is'
if (names.isEmpty()) {
boolean chose = c.refs instanceof List && !((List) c.refs).isEmpty() || c.ref != null
return chose ? "mode ${is} (a mode this rule does not declare)".toString() : "mode ${is} (no mode chosen)".toString()
}
return "mode ${is} ${rList(names, 'or')}${rNowBracket(doc, c)}".toString()
case 'timeWindow':
Map nw = rNowWindowOf(doc, c)
String fromAt = nw?.from != null ? " (${nw.from})" : ''
String toAt = nw?.to != null ? " (${nw.to})" : ''
return "time ${neg ? 'not ' : ''}between ${rTimeSpec(c.from, c.fromOffsetMinutes, doc)}${fromAt} and ${rTimeSpec(c.to, c.toOffsetMinutes, doc)}${toAt}".toString()
case 'rulePaused':
return "the rule ${rName(doc, c.ref)} is ${(c.value == false) != neg ? 'not paused' : 'paused'}${rNowBracket(doc, c)}".toString()
case 'waitOutcome':
if (neg) return null
return (c.value == 'timeout' ? 'wait timed out' : 'wait came in time')
case 'hsmStatus':
return "HSM's status ${neg ? 'is not' : 'is'} ${rHsmSaid((List) (c.value ?: []))}${rNowBracket(doc, c)}".toString()
case 'triggeredBy':
List started = ((List) (c.triggers ?: [])).collect { rStartedBy(doc, it) }
return "${neg ? 'not ' : ''}started by ${started.join(' or ')}".toString()
}
return neg ? null : "[unrecognised condition ${c.type}]".toString()
}
@Field static final Map RENDER_SINCE_VERBS = [
contact : [open: 'opened', closed: 'closed'], door: [open: 'opened', closed: 'closed'], valve: [open: 'opened', closed: 'closed'],
windowShade: [open: 'opened', closed: 'closed'], switch: [on: 'turned on', off: 'turned off'], lock: [locked: 'locked', unlocked: 'unlocked'],
presence: [present: 'arrived', 'not present': 'left'], motion: [active: 'detected motion', inactive: 'stopped detecting motion']]
String rSinceVerb(Map doc, Map c) {
Object v = c.containsKey('value') ? ((Map) (RENDER_SINCE_VERBS[c.attribute as String] ?: [:])).get(c.value as String) : null
return v == null ? null : "${rName(doc, c.ref)} ${v}".toString()
}
String rSinceWhat(Map doc, Map c) {
String who = rName(doc, c.ref)
if (c.attribute == null) return "${who} last reported anything".toString()
if (!c.containsKey('value')) return "${rWhose(doc, c.ref, c.attribute)} was last reported".toString()
if (c.attribute in RENDER_SELF_VALUES) return "${who} was last reported ${rValueSaid(c.attribute, c.value)}".toString()
return "${rWhose(doc, c.ref, c.attribute)} was last reported as ${c.value}".toString()
}
String rDateRangeSaid(Map doc, Map c, boolean neg) {
Closure yearly = { Object x -> x instanceof String && ((String) x) ==~ /\d{2}-\d{2}/ }
boolean everyYear = yearly(c.from) && (c.to == null || yearly(c.to))
Closure day = { Object x -> x instanceof Map ? rName(doc, ((Map) x).ref) : rDateSaid(x as String, !everyYear) }
String is = neg ? 'is not' : 'is'
boolean oneDay = c.to == null || c.to == c.from
String said = oneDay ? "the date ${is} ${day(c.from)}".toString() : "the date ${is} between ${day(c.from)} and ${day(c.to)}".toString()
String now = rNowBracket(doc, c)
if (oneDay && now) now = now.replaceAll(/^ \((\S+) to \1\)$/, ' ($1)')
if (!everyYear) return said + now
return now ? "${said} (every year: ${now.substring(2, now.length() - 1)})".toString() : "${said} (every year)".toString()
}
String rDeviceCondition(Map doc, Map c, boolean neg) {
List keys = []
if (c.ref) keys << c.ref
if (c.refs instanceof List) keys.addAll((List) c.refs)
if (neg && keys.size() > 1) return null
boolean all = c.match == 'all'
List names = keys.collect { rName(doc, it) }
String who = names.isEmpty() ? '(no device chosen)' : names.size() == 1 ? names[0] as String : "${all ? 'all of' : 'any of'} ${rList(names, all ? 'and' : 'or')}".toString()
String fresh = c.freshSeconds != null ? " (reading no older than ${rSeconds(c.freshSeconds)})" : ''
String op = c.op ?: 'is'
if (neg && RENDER_NOT_OPS[op] == null) return null
String opSaid = (neg ? RENDER_NOT_OPS[op] : RENDER_OPS[op]) ?: op
String buttonVerb = [pushed: 'pushed', held: 'held', doubleTapped: 'double-tapped', released: 'released'].get(c.attribute)
if (buttonVerb != null && keys.size() == 1 && op == 'is') {
return "the last button ${buttonVerb} on ${who} was ${neg ? 'not ' : ''}number ${c.value}${fresh}".toString()
}
if (c.attribute == null) return "${who} (no reading chosen)".toString()
String whose = names.size() > 1 ? "the ${rAttr(c.attribute)} of ${all ? 'each of' : 'any of'} ${rList(names, all ? 'and' : 'or')}".toString()
: "the ${rAttr(c.attribute)} of ${who}".toString()
String shortWho = "${names.size() > 1 ? rWhoMany(names, all) : who} ${rAttr(c.attribute)}".toString()
String shortOp = opSaid in ['is above', 'is below', 'is at least', 'is at most', 'is between', 'is not between'] ? opSaid.substring(3) : opSaid
Map word = c.everyday instanceof String ? EVERYDAY_WORDS.get(c.everyday) : null
if (word != null) {
String how = op == 'matches' ? "as ${who} reports it".toString()
: "${whose} ${RENDER_OPS[op] ?: op}${rCompareValue(doc, c)}".toString()
return "it is ${neg ? 'not ' : ''}${word.say} (${how})${fresh}${rNowBracket(doc, c)}".toString()
}
if (c.attribute in RENDER_SELF_VALUES && (op == 'is' || op == 'isNot') && !(c.value instanceof Map)) {
boolean not = (op == 'isNot') != neg
boolean plural = names.size() > 1 && all
String whoS = names.size() > 1 ? rWhoMany(names, all) : who
List sv = ((Map) (RENDER_STATE_VERBS[c.attribute as String] ?: [:])).get(c.value as String)
if (sv != null && !not) return "${whoS} ${sv[plural ? 1 : 0]}${fresh}${rNowBracket(doc, c)}".toString()
if (sv != null && c.value == 'active') return "${whoS} ${plural ? 'do' : 'does'} not detect motion${fresh}${rNowBracket(doc, c)}".toString()
String verb = plural ? 'are' : 'is'
String said = c.containsKey('value') ? ' ' + rValueSaid(c.attribute, c.value) : rCompareValue(doc, c)
return "${whoS} ${verb}${not ? ' not' : ''}${said}${fresh}${rNowBracket(doc, c)}".toString()
}
String cv = rCompareValue(doc, c).replaceFirst(/(\d) (lux|W|kWh|K|V|A|ppm)$/, '$1')
return "${shortWho} ${shortOp}${cv}${fresh}${rNowNumbers(doc, keys, c.attribute)}".toString()
}
String rNowNumbers(Map doc, List keys, Object attribute) {
Map ctx = rNowCtx(doc)
if (ctx == null || attribute == null || keys.isEmpty() || keys.size() > 3) return ''
Map devs = (((Map) ctx.inv).devices ?: [:])
List vals = keys.collect { Object k ->
Map ref = ((Map) (doc.refs ?: [:])).get(k)
Map dev = ref?.kind == 'device' && ref.id != null ? devs.get(ref.id as String) : null
Object st = dev == null || dev.valuesRead == false ? null : ((Map) (dev.currentStates ?: [:])).get(attribute as String)
st instanceof Map ? ((Map) st).value : null
}
if (vals.any { !(it instanceof Number || (it instanceof String && ((String) it) ==~ /-?\d+(\.\d+)?/)) }) return ''
return " (${vals.collect { rNowSay(it) }.join(', ')})".toString()
}
String rStartedBy(Map doc, Object index) {
List triggers = (doc.triggers ?: [])
int n = (index instanceof Number) ? (index as int) : -1
if (n < 0 || n >= triggers.size() || !(triggers[n] instanceof Map)) return "[unknown trigger ${index}]".toString()
Map t = triggers[n]
if (t.kind == 'button') {
String verb = [pushed: 'pushed', held: 'held', doubleTapped: 'double-tapped', released: 'released'].get(t.action ?: 'pushed') ?: (t.action as String)
boolean several = triggers.findAll { it instanceof Map && ((Map) it).kind == 'button' }.collect { ((Map) it).ref }.unique().size() > 1
return "Button ${t.number} ${verb}${several ? ' on ' + rName(doc, t.ref) : ''}".toString()
}
Map bare = new LinkedHashMap(t); bare.remove('condition')
String said = renderTrigger(doc, bare)
return said.startsWith('it is ') ? said.substring(6) : said
}
@Field static final String RENDER_NOW = '_now'
Map rNowCtx(Map doc) { Object c = doc?.get(RENDER_NOW); return c instanceof Map ? c : null }
String rNowSay(Object v) {
if (v instanceof BigDecimal) return ((BigDecimal) v).stripTrailingZeros().toPlainString()
if (v instanceof Double || v instanceof Float) return new BigDecimal(v.toString()).stripTrailingZeros().toPlainString()
String s = v == null ? '' : v.toString()
return s.length() > 40 ? s.take(39) + '…' : s
}
@Field static final Map RENDER_HSM_WORDS = [armedAway: 'Armed away', armingAway: 'Arming away', armedHome: 'Armed home',
armingHome: 'Arming home', armedNight: 'Armed night', armingNight: 'Arming night', disarmed: 'Disarmed', allDisarmed: 'All disarmed']
@Field static final List RENDER_MONTHS = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September',
'October', 'November', 'December']
String rDateSaid(String d, boolean yearly = true) {
java.util.regex.Matcher m = (d ?: '') =~ /^(?:(\d{4})-)?(\d{2})-(\d{2})$/
if (!m.matches()) return d
int mo = m.group(2) as int
if (mo < 1 || mo > 12) return d
String said = "${m.group(3) as int} ${RENDER_MONTHS[mo - 1]}".toString()
return m.group(1) != null ? "${said} ${m.group(1)}".toString() : (yearly ? "${said} (every year)".toString() : said)
}
String rHsmSaid(List values) {
return values.collect { Object v ->
String w = (RENDER_HSM_WORDS[v?.toString()] ?: v?.toString()) as String
w ? w.substring(0, 1).toLowerCase() + w.substring(1) : w
}.join(' or ')
}
String rNowBracket(Map doc, Map node) {
Object ctx = doc?.get(RENDER_NOW)
Object f = ctx instanceof Map ? ((Map) ctx).note : null
if (!(f instanceof Closure)) return ''
String n = null
try { n = (String) ((Closure) f).call(doc, node) } catch (Exception e) { n = null }
return n == null ? '' : " (${n})".toString()
}
Map rNowWindowOf(Map doc, Map node) {
Object ctx = doc?.get(RENDER_NOW)
Object f = ctx instanceof Map ? ((Map) ctx).window : null
if (!(f instanceof Closure)) return null
try { return ((Closure) f).call(doc, node) } catch (Exception e) { return null }
}
@Field static final int MIG_CONFIRM_TRIES = 3
@Field static final long MIG_CONFIRM_GAP_MS = 250L
@Field static final String MIGRATION_PAGE_FILE = 'hai-migration.html'
@Field static final String MIGRATION_PAGE_SHA256 = '0b6c786234bec30c6dca2b314a7c4d854a15ab2c1bc7ba7ac0b79164ae5fd0dd'
@Field static final String MIG_PROV_OK = 'ok'
@Field static final String MIG_PROV_PARTIAL = 'partial'
@Field static final String MIG_PROV_ABSENT = 'absent'
@Field static final String MIG_PROV_INCOMPATIBLE = 'incompatible'
@Field static final String MIG_PROV_STALE = 'stale'
@Field static final String MIG_PROV_BROKEN = 'broken'
Map migProvider(Map decode, Long nowMs = null) {
if (decode == null) {
return [state: MIG_PROV_ABSENT, note: 'Automation Map has not been asked for a decode yet.']
}
if (decode.ok != true && decode.code == 'HAM_UNINSTALLED') {
return [state: MIG_PROV_ABSENT, code: 'HAM_UNINSTALLED', note: MIG_AM_UNINSTALLED]
}
if (decode.ok != true) {
String code = decode.code as String
String state = MIG_PROV_BROKEN
if (code == 'HAM_ABSENT' || code == 'HAM_NO_READER') state = MIG_PROV_ABSENT
if (code == 'HAM_CONTRACT' || code == 'HAM_SCHEMA' || code == 'HAM_VOCABULARY' || code == 'HAM_CHANNEL') {
state = MIG_PROV_INCOMPATIBLE
}
String can = 'The Rule Machine rules below still list, and you can still see which side is live, ' +
'because HAI reads those itself. There are no readings of what each rule does.'
return [state: state, code: code, note: ((decode.message ?: 'Automation Map did not answer.') + ' ' + can).toString()]
}
String readAt = migLater(decode.writtenAt as String, decode.generatedAt as String)
String age = migAgeWords(readAt, nowMs)
boolean stale = migStale(decode, nowMs)
boolean readLater = readAt != null && decode.generatedAt != null && readAt != (decode.generatedAt as String)
String note = (readLater
? "Automation Map last read rules ${age} (last full scan ${migAgeWords(decode.generatedAt as String, nowMs)})".toString()
: "Automation Map read this hub ${age}".toString()) +
(decode.partial == true ? ' and did not finish: some rules may be missing or thin.' : '.')
if (stale) {
note = note + (" Automation Map expects to re-read this hub at least every " +
"${migHours(decode.staleAfterSeconds as long)}, so this is out of date and nothing " +
'will be copied from it. Re-scan in Automation Map.').toString()
} else if (decode.staleAfterSeconds == null) {
note = note + (decode.autoScanEnabled == true
? ' It states no maximum age for a reading, so how current this is is yours to judge.'
: ' Automatic scanning is off in Automation Map, so it states no maximum age and nothing is' +
' watching how old this gets.')
}
String state = stale ? MIG_PROV_STALE : (decode.partial == true ? MIG_PROV_PARTIAL : MIG_PROV_OK)
return [state: state, count: decode.count, generatedAt: readAt, scannedAt: decode.generatedAt, partial: decode.partial == true,
stale: stale, staleAfterSeconds: decode.staleAfterSeconds, note: note]
}
@Field static final String MIG_AM_UNINSTALLED = 'Automation Map is not installed. Its last reading is ignored; install it and scan to copy rules.'
Map migDecodeInstalled(Map decode, Collection installed) {
if (decode == null || decode.ok != true || installed == null) return decode
Object id = ((Map) (decode.instance instanceof Map ? decode.instance : [:])).appId
if (id == null || installed.any { it?.toString() == id.toString() }) return decode
return [ok: false, code: 'HAM_UNINSTALLED', message: MIG_AM_UNINSTALLED, sourceFile: decode.sourceFile,
sourceVersion: decode.sourceVersion, sourceChannel: decode.sourceChannel]
}
boolean migStale(Map decode, Long nowMs) {
Object limit = decode?.staleAfterSeconds
if (!(limit instanceof Number) || nowMs == null || decode.generatedAt == null) return false
long then
try {
then = java.time.Instant.parse(decode.generatedAt as String).toEpochMilli()
} catch (Exception ignored) {
return false
}
return (nowMs - then) > ((limit as long) * 1000L)
}
String migHours(long secs) {
if (secs < 5400L) return "${Math.max(1L, secs.intdiv(60L))} minutes".toString()
if (secs < 172800L) return "${Math.round(secs / 3600.0d)} hours".toString()
return "${Math.round(secs / 86400.0d)} days".toString()
}
String migLater(String a, String b) {
if (a == null) return b
if (b == null) return a
try { return java.time.Instant.parse(a).isAfter(java.time.Instant.parse(b)) ? a : b } catch (Exception e) { return b }
}
String migAgeWords(String generatedAt, Long nowMs) {
if (generatedAt == null) return 'at an unrecorded time'
if (nowMs == null) return "at ${generatedAt}".toString()
long then
try {
then = java.time.Instant.parse(generatedAt).toEpochMilli()
} catch (Exception ignored) {
return "at ${generatedAt}".toString()
}
long secs = Math.max(0L, (nowMs - then).intdiv(1000L))
if (secs < 120L) return 'just now'
if (secs < 7200L) return "${secs.intdiv(60L)} minutes ago".toString()
if (secs < 172800L) return "${secs.intdiv(3600L)} hours ago".toString()
return "${secs.intdiv(86400L)} days ago".toString()
}
@Field static final String MIG_LIVE_RM = 'rm'
@Field static final String MIG_LIVE_HAI = 'hai'
@Field static final String MIG_LIVE_BOTH = 'both'
@Field static final String MIG_LIVE_NEITHER = 'neither'
@Field static final Map MIG_OPS = [
clone : 'Create a disabled HAI copy',
switchOver : 'Switch over: pause the RM rule and activate the HAI copy',
switchBack : 'Switch back: deactivate the HAI copy and resume the RM rule',
deleteClone : 'Delete the HAI copy',
deleteOriginal: 'Delete the Rule Machine rule',
markTested : 'Mark the HAI copy as tested',
recopy : 'Update the HAI copy from the Rule Machine rule'
]
Map migPairs(Object st) {
Object p = st instanceof Map ? ((Map) st).migPairs : null
return p instanceof Map ? p : [:]
}
String migRmRuleUrl(Object rmId) {
return "/installedapp/configure/${rmId}".toString()
}
List migRows(List rmRows, Collection pausedIds, Map pairs, Map haiRules,
Map decode = null, Collection known = null, Map detail = null, Collection allowed = null,
Map limits = null, Collection checkedIds = null, Collection stoppedIds = null,
Collection disabledIds = null, Collection onlyIds = null, Map timing = null) {
Set only = onlyIds == null ? null : ((Collection) onlyIds).collect { it.toString() } as Set
Map aux = [sIdx: migRuleIndex(decode), dIdx: migRuleIndex(detail),
rIdx: detail?.ok == true ? rmRulesIndex((List) (detail.rules ?: [])) : null, timing: timing]
Map kept = migAssessKept(decode, detail, known, allowed, limits)
Set disabled = ((disabledIds ?: []) as Collection).collect { it.toString() } as Set
Set paused = ((pausedIds ?: []) as Collection).collect { it.toString() } as Set
Set checked = checkedIds == null ? null : ((Collection) checkedIds).collect { it.toString() } as Set
Set stopped = ((stoppedIds ?: []) as Collection).collect { it.toString() } as Set
return ((rmRows ?: []) as List).collect { Object ro ->
Map r = ro
String rmId = r.id as String
Map pair = ((pairs ?: [:]).get(rmId) ?: [:])
String haiId = pair.haiRuleId as String
Map hai = haiId == null ? null : ((haiRules ?: [:]).get(haiId))
if (hai?.state == 'removed') hai = null
Map orphan = null
if (haiId == null && rmId != null) {
Map o = ((haiRules ?: [:]).get(('rm:' + rmId).toString()))
if (o != null && o.state != 'removed' && o.state != 'held') orphan = o
}
boolean rmDisabled = disabled.contains(rmId)
Boolean rmPaused = rmDisabled ? false : paused.contains(rmId) ? true : (checked == null || checked.contains(rmId) ? false : null)
boolean rmStopped = !rmDisabled && rmPaused == false && stopped.contains(rmId)
boolean haiActive = hai != null && hai.state == 'active'
Map row = [
rmId : rmId,
rmName : r.name as String,
rmPaused: rmPaused,
rmStopped: rmStopped,
rmDisabled: rmDisabled,
livePolled: haiId != null,
rmUrl : migRmRuleUrl(rmId),
haiId : haiId,
haiName : hai == null ? null : (hai.name as String),
haiState: hai == null ? null : (hai.state as String),
haiBytes: hai == null ? null : hai.bytes,
haiChildId: hai == null ? null : (hai.childId as String),
haiMissing: haiId != null && hai == null,
phase : (pair.phase ?: 'none') as String,
rmWasPaused: pair.rmWasPaused == true,
live : haiId == null || rmPaused == null ? null : migLive(rmPaused || rmStopped || rmDisabled, haiActive)
]
if (orphan != null) {
row.unpairedHaiId = ('rm:' + rmId).toString()
row.unpairedState = orphan.state as String
row.unpairedLive = rmPaused == null ? null : migLive(rmPaused || rmStopped || rmDisabled, orphan.state == 'active')
}
if (only == null || only.contains(rmId)) {
long t0 = migClock()
Object had = kept == null || rmId == null ? null : kept.get(rmId)
if (had instanceof Map) {
row.putAll((Map) hamSettled(had))
migTime(timing, 'reused', t0, 1)
} else {
Map a = migAssess(decode, rmId, known, detail, allowed, limits, aux)
if (kept != null && rmId != null && kept.size() < MIG_ASSESS_CACHE_MAX) kept.put(rmId, hamSettled(a))
row.putAll(a)
migTime(timing, 'assess', t0, 1)
}
long t1 = migClock()
Map selfRule = migIndexed((Map) aux.dIdx, rmId)
Set fixes = rmRestartRepairTargets(selfRule)
boolean onlyRepairs = !fixes.isEmpty() && ((List) (selfRule?.steps ?: [])).every { Object so ->
Map s = so
return s.kind != 'action' || (rmSetsPbTrue(s) && !((List) (s.ruleTargets ?: [])).isEmpty())
}
if (onlyRepairs && fixes.every { Object t -> ((Map) ((pairs ?: [:]).get(t as String) ?: [:])).phase == 'switched' }) {
row.repairNote = 'Every rule this one repairs now runs in HAI, so it repairs nothing. It can stay paused.'
}
migTime(timing, 'repair notes', t1, 0)
}
if (hai?.state == 'held' && pair.heldReason) {
if (!(row.warnings instanceof List)) row.warnings = []
((List) row.warnings) << [kind: 'refused', names: [], blocking: false,
message: "The copy could not go on the hub: ${pair.heldReason}. Once that is fixed, Switch over starts it, or Copy again.".toString()]
}
if (haiId != null && hai != null && pair.rmPrint && row.rmPrint && pair.rmPrint != row.rmPrint) {
if (!(row.warnings instanceof List)) row.warnings = []
((List) row.warnings) << [kind: 'drift', names: [], blocking: false,
message: 'The Rule Machine rule has changed since its HAI copy was made, so the copy still does what the rule used to. HAI updates the copy itself after Automation Map\'s next scan, keeping it stopped or running as it is now; Update the clone does it now.']
}
if (haiId != null && pair.testedAt != null) { row.testedAt = pair.testedAt; row.testedBy = pair.testedBy }
if (haiId != null && pair.dryRunAt != null) { row.dryRunAt = pair.dryRunAt; row.dryRunOk = pair.dryRunOk == true }
if (pair.phase != 'switched' && hai != null && hai.lastRunAt != null) row.copyLastRunAt = hai.lastRunAt
if (pair.phase == 'switched' && hai != null) {
row.haiLastRunAt = hai.lastRunAt
if (hai.lastRunProblem) {
if (!(row.warnings instanceof List)) row.warnings = []
((List) row.warnings) << [kind: 'watch', names: [], blocking: false,
message: "The HAI copy's last run went wrong: ${hai.lastRunProblem}. If it happens again, Switch back to Rule Machine.".toString()]
}
}
long t2 = migClock()
row.ops = migOps(row)
migTime(timing, 'ops', t2, 0)
return row
}
}
@Field static final java.util.concurrent.ConcurrentHashMap MIG_ASSESS_CACHE = new java.util.concurrent.ConcurrentHashMap()
@Field static final int MIG_ASSESS_CACHE_MAX = 400
Map migAssessKept(Map decode, Map detail, Collection known, Collection allowed, Map limits) {
if (decode?.readKey == null || (detail != null && detail.readKey == null)) return null
String key = [decode.readKey, decode.ok, decode.code, detail?.readKey, detail?.ok,
known == null ? 'none' : "${known.size()}:${known.hashCode()}",
allowed == null ? 'none' : migKeyText(allowed), migKeyText(limits)].join('|')
Map set = MIG_ASSESS_CACHE.get('set')
if (set == null || set.key != key) {
set = [key: key, rules: new java.util.concurrent.ConcurrentHashMap()]
MIG_ASSESS_CACHE.put('set', set)
}
return set.rules
}
String migKeyText(Object v) {
if (v instanceof Map) return '{' + ((Map) v).collect { k, x -> "${k}=${migKeyText(x)}".toString() }.sort().join(',') + '}'
if (v instanceof Collection) return '[' + ((Collection) v).collect { migKeyText(it) }.sort().join(',') + ']'
return String.valueOf(v)
}
Map migRuleIndex(Map decode) {
if (decode == null || decode.ok != true) return [:]
return rmRulesIndex((List) (decode.rules ?: [])).byId
}
Map migIndexed(Map idx, Object ruleId) {
if (idx == null || idx.isEmpty()) return null
String want = ruleId == null ? null : ruleId.toString().trim()
if (want == null || want.isEmpty()) return null
String bare = want.startsWith('a') ? want.substring(1) : want
return rmFirstById(idx, [want, 'a' + bare, bare])
}
long migClock() { return new Date().getTime() }
void migTime(Map timing, String k, long t0, int n) {
if (timing == null) return
timing.put(k, ((timing.get(k) ?: 0L) as long) + (migClock() - t0))
if (n > 0) timing.put(k + ' rules', ((timing.get(k + ' rules') ?: 0) as int) + n)
}
Map migAssess(Map decode, Object rmId, Collection known, Map detail = null, Collection allowed = null,
Map limits = null, Map aux = null) {
Map timing = aux?.timing
Map rule = aux != null ? migIndexed((Map) aux.sIdx, rmId) : hamRule(decode, rmId)
if (rule == null) {
return [verdict: null, verdictReasons: [], complexity: null,
decoded: decode != null && decode.ok == true ? false : null,
unread: decode != null && decode.ok == true,
amUninstalled: decode != null && decode.ok != true && decode.code == 'HAM_UNINSTALLED']
}
Map conds = null
Map dRule = aux != null ? migIndexed((Map) aux.dIdx, rmId) : hamRule(detail, rmId)
long tc = migClock()
if (dRule != null) {
Map built = rmConditions(dRule)
int uses = ((List) (dRule.conditions ?: [])).size()
conds = built.ok == true
? [ok: true, count: uses, message: uses == 0
? 'This rule has no conditions.'
: "HAI can rebuild ${uses == 1 ? 'the condition' : "all ${uses} conditions"} in this rule.".toString(),
rendered: uses == 0 ? null : rmRendered(dRule, built.node)]
: [ok: false, count: uses, code: built.code, message: built.message]
}
migTime(timing, 'conditions', tc, 0)
long tk = migClock()
Map coupling = dRule == null ? null : rmCoupling(dRule, (detail?.rules ?: []), aux?.rIdx)
migTime(timing, 'coupling', tk, 0)
Map cov = hamCoverage(rule, known)
List reasons = new ArrayList((List) (cov.reasons ?: []))
if (conds != null) reasons << (conds.message as String)
List warnings = []
if (coupling != null && !((List) coupling.inbound).isEmpty()) {
List inb = coupling.inbound
List repair = (coupling.inboundRestartRepair ?: [])
List repairNoted = repair.containsAll(inb) ? [] : inb.findAll { repair.contains(it) }
inb = inb.findAll { !repairNoted.contains(it) }
warnings << [kind: 'rules', names: inb,
message: ("${inb.size()} other rule${inb.size() == 1 ? '' : 's'} reach into this one: " +
"${inb.take(4).join(', ')}${inb.size() > 4 ? ' and others' : ''}. Move this one " +
'alone and they will go on commanding the paused Rule Machine copy. Nothing ' +
'errors; the link stops working and the symptom shows up in those rules, not ' +
'this one.').toString()]
List pb = ((List) (coupling.inboundPb ?: [])).findAll { !repairNoted.contains(it) }
if (!pb.isEmpty()) {
Map w = warnings[-1]
w.pbNames = pb
w.pbOnlyNames = ((List) (coupling.inboundPbOnly ?: [])).findAll { !repairNoted.contains(it) }
w.message = ((w.message as String) + " ${pb.take(4).join(', ')}${pb.size() > 4 ? ' and others' : ''} " +
"set${pb.size() == 1 ? 's' : ''} this rule's private boolean, often to repair a cooldown " +
'after a restart. The HAI copy keeps its delays and its private boolean through a restart, ' +
'so it does not need that repair. Once this rule is switched over, a caller running on HAI ' +
'sets the HAI copy, but a caller still in Rule Machine sets the paused Rule Machine rule, so ' +
'switch those callers over too.').toString()
}
if (!repair.isEmpty() && repair.containsAll(inb)) {
Map w = warnings[-1]
w.restartRepair = true
w.message = ("${repair.take(4).join(', ')}${repair.size() > 4 ? ' and others' : ''} " +
"set${repair.size() == 1 ? 's' : ''} this rule's private boolean after a hub restart. The HAI " +
'copy does not need that: it keeps its delays and private boolean through a restart.').toString()
}
if (!repairNoted.isEmpty()) {
warnings << [kind: 'rules', restartRepair: true, names: repairNoted, pbNames: repairNoted, pbOnlyNames: repairNoted,
message: ("${repairNoted.take(4).join(', ')}${repairNoted.size() > 4 ? ' and others' : ''} " +
"set${repairNoted.size() == 1 ? 's' : ''} this rule's private boolean after a hub restart. The " +
'HAI copy does not need that: it keeps its delays and private boolean through a restart.').toString()]
}
}
if (dRule != null && allowed != null) {
List unapproved = rmUnapprovedDevices(dRule, allowed)
if (!unapproved.isEmpty()) {
warnings << [kind: 'devices', names: unapproved, ids: rmUnapprovedDeviceIds(dRule, allowed), blocking: true,
message: ("This rule uses ${unapproved.size()} device${unapproved.size() == 1 ? '' : 's'} HAI " +
"is not allowed to use: ${unapproved.take(4).join(', ')}" +
"${unapproved.size() > 4 ? ' and others' : ''}. Select ${unapproved.size() == 1 ? 'it' : 'them'} " +
"in HAI Engine's devices first. HAI will not copy this rule until then.").toString()]
}
}
if (dRule != null && limits?.disabled instanceof Collection) {
Set off = ((Collection) limits.disabled).collect { String a = it as String; a.startsWith('dev:') ? a.substring(4) : a } as Set
List names = rmDevicesNamed(dRule).findAll { Object k, Object v -> off.contains(k as String) }.values().toList().sort()
if (!names.isEmpty()) {
warnings << [kind: 'disabled', names: names, blocking: false,
message: ("This rule uses ${names.size() == 1 ? 'a device' : names.size() + ' devices'} disabled on this hub: " +
"${names.take(4).join(', ')}${names.size() > 4 ? ' and others' : ''}. HAI can copy it, but will not " +
"switch over to it until ${names.size() == 1 ? 'it is' : 'they are'} enabled in Devices.").toString()]
}
}
Map rebuild = null
boolean devicesBlocked = warnings.any { ((Map) it).kind == 'devices' }
if (dRule != null && conds?.ok == true && !devicesBlocked) {
long tr = migClock()
Map made = migRebuildCached(dRule, detail, limits)
migTime(timing, 'convert', tr, 0)
rebuild = made.ok == true
? [ok: true, triggers: made.triggers, steps: made.steps,
invoked: made.invoked == true, skipped: made.skipped, behaviour: made.behaviour]
: [ok: false, code: made.code, message: made.message]
if (made.ok == true && limits != null) warnings.addAll(migPermissionBlocksFrom((Map) made.perm, limits))
if (made.ok == true && made.hubPower != null) {
Map line = ((List) (made.behaviour ?: [])).find { ((Map) it).key == 'hubPower' }
warnings << [kind: 'hubPower', names: ['the hub'], blocking: false,
message: (line?.text as String) ?: 'This rule reboots or shuts down your hub. Tick "Copy it anyway" on its row to copy it.']
}
}
String verdict = cov.verdict as String
if (verdict == 'ready' && dRule != null) {
String refusal = conds?.ok == false ? (conds.message as String)
: (warnings.find { ((Map) it).blocking == true } as Map)?.message as String
if (refusal == null && rebuild?.ok == false) refusal = (rebuild.message as String) ?: 'HAI cannot rebuild this rule.'
if (refusal == null && rebuild == null) refusal = 'HAI did not rebuild this rule, so it cannot say a copy would work.'
if (refusal != null) {
verdict = 'needs-decision'
reasons.remove(refusal)
reasons.add(0, refusal)
}
}
if (verdict == 'needs-decision' && dRule != null && conds?.ok == true && rebuild?.ok == true &&
!warnings.any { ((Map) it).blocking == true }) {
verdict = 'ready'
reasons.removeAll { (it as String)?.startsWith('HAI has no mapping for ') }
}
Map partial = dRule == null ? null : rmDecodeFailed(dRule)
if (partial != null) {
verdict = 'blocked'
reasons.remove(partial.message as String)
reasons.add(0, partial.message as String)
}
Map power = warnings.find { ((Map) it).kind == 'hubPower' }
if (power != null && verdict == 'ready') {
verdict = 'needs-decision'
reasons.remove(power.message as String)
reasons.add(0, power.message as String)
}
String emptyWhy = conds?.code == 'RM_RULE_EMPTY' ? (conds.message as String)
: rebuild?.code == 'RM_RULE_EMPTY' ? (rebuild.message as String) : null
if (emptyWhy != null) {
verdict = 'empty'
reasons = [emptyWhy]
}
long tp = migClock()
String print = migPrint(dRule)
migTime(timing, 'fingerprint', tp, 0)
return [verdict: verdict, verdictReasons: reasons, unmapped: cov.missing, rmPrint: print,
conditions: conds, rebuild: rebuild, coupling: coupling, warnings: warnings,
complexity: hamComplexity(rule, known), decoded: rule.hasDecodedFlow == true,
steps: rule.stepCount, engine: rule.engine, rmNameSeen: rule.name]
}
String migPrint(Map dRule) {
if (dRule == null) return null
String text = groovy.json.JsonOutput.toJson([t: dRule.triggers, c: dRule.conditions, e: dRule.expressions, a: dRule.actions])
return java.security.MessageDigest.getInstance('SHA-256').digest(text.getBytes('UTF-8')).toList().take(6).collect { String.format('%02x', it) }.join('')
}
@Field static final java.util.concurrent.ConcurrentHashMap MIG_REBUILD_CACHE = new java.util.concurrent.ConcurrentHashMap()
@Field static final int MIG_REBUILD_CACHE_MAX = 400
Map migRebuildCached(Map dRule, Map detail, Map limits) {
String file = detail == null ? null : [detail.sourceFile, detail.writtenAt, detail.generatedAt, detail.sourceVersion].join('|')
String key = null
if (detail?.readKey != null) file = 'read|' + (detail.readKey as String)
if (file != null && (detail.readKey != null || detail.writtenAt != null || detail.generatedAt != null)) {
if (MIG_REBUILD_CACHE.get('file') != file) { MIG_REBUILD_CACHE.clear(); MIG_REBUILD_CACHE.put('file', file) }
String one = null
if (detail.readKey != null) one = dRule?.id == null ? null : 'id:' + (dRule.id as String)
else { try { one = jsonHash(dRule) } catch (Exception e) { one = null } }
if (one != null) key = "${one}|${((Collection) (limits?.hubAddresses ?: [])).join(',')}".toString()
}
Object had = key == null ? null : MIG_REBUILD_CACHE.get(key)
if (had instanceof Map) {
Map copy = new LinkedHashMap((Map) had)
if (copy.behaviour instanceof List) copy.behaviour = new ArrayList((List) copy.behaviour)
return copy
}
Map made = rmDecodeTooOld(detail) ?: rmRebuild(dRule, (detail?.rules ?: []), detail?.hubVariables, null, null,
(Collection) limits?.hubAddresses)
Map kept = made.ok == true
? [ok: true, triggers: ((List) made.doc.triggers).size(), steps: ((List) made.doc.actions).size(), invoked: made.invoked == true,
skipped: made.skipped, behaviour: made.behaviour, hubPower: made.hubPower, perm: migPermissionFacts((Map) made.doc)]
: [ok: false, code: made.code, message: made.message]
if (key != null && (MIG_REBUILD_CACHE.size() < MIG_REBUILD_CACHE_MAX || MIG_REBUILD_CACHE.containsKey(key))) MIG_REBUILD_CACHE.put(key, kept)
return kept
}
Map migPermissionFacts(Map doc) {
Map refs = (doc?.refs instanceof Map ? doc.refs : [:])
Set written = [] as Set
boolean setsMode = false
boolean powers = false
Closure walk
walk = { Object o ->
if (o instanceof List) { ((List) o).each { walk(it) }; return }
if (!(o instanceof Map)) return
Map m = o
if (m.type == 'setMode') setsMode = true
if (HUB_POWER_TYPES.contains(m.type)) powers = true
if (m.type == 'setVariable' && m.ref instanceof String) written << m.ref
if ((m.type == 'runRule' || m.type == 'http') && m.result instanceof String) written << m.result
if (m.type == 'ping' && m.into instanceof Map) ((Map) m.into).values().each { if (it instanceof String) written << it }
m.each { Object k, Object v -> if (v instanceof Map || v instanceof List) walk(v) }
}
walk(doc?.actions)
walk(doc?.onFailure)
List hubWritten = written.collect { Object k -> refs.get(k) }
.findAll { Map r -> r != null && r.kind == 'variable' && (r.scope ?: 'hub') == 'hub' }
.collect { Map r -> (r.name ?: '') as String }
return [hubWritten: hubWritten, setsMode: setsMode, powers: powers]
}
List migPermissionBlocksFrom(Map facts, Map limits) {
List out = []
boolean setsMode = facts?.setsMode == true
boolean powers = facts?.powers == true
if (limits.writable instanceof Collection) {
Set ok = ((Collection) limits.writable).collect { it.toString() } as Set
List names = ((List) (facts?.hubWritten ?: [])).findAll { !ok.contains(it as String) }.collect { it as String }.unique().sort()
if (!names.isEmpty()) {
String list = "${names.take(4).join(', ')}${names.size() > 4 ? ' and others' : ''}".toString()
boolean one = names.size() == 1
out << [kind: 'variables', names: names, blocking: false,
message: ("Changes the hub variable${one ? '' : 's'} ${list}, which HAI rules may not change yet, so it cannot be promoted until " +
"${one ? 'it is' : 'they are'} added to Approved hub variables on the HAI Engine page. It can be cloned and " +
'shadowed: the clone is off and changes nothing.').toString()]
}
}
if (setsMode && limits.modeAllowed == false) {
out << [kind: 'mode', names: ['the mode'], blocking: true,
message: 'This rule sets the mode, and HAI rules may not. Turn on "Allow rules to change the mode" on the HAI Engine page first. HAI will not copy this rule until then.']
}
if (powers && limits.hubPowerAllowed == false) {
out << [kind: 'hubPowerOff', names: ['the hub'], blocking: true,
message: 'This rule reboots or shuts down the hub, and HAI rules may not. Turn on "Allow rules to reboot or shut down the hub" on the HAI Engine page first. HAI will not copy this rule until then.']
}
return out
}
String migLive(boolean rmPaused, boolean haiActive) {
if (!rmPaused && haiActive) return MIG_LIVE_BOTH
if (!rmPaused) return MIG_LIVE_RM
if (haiActive) return MIG_LIVE_HAI
return MIG_LIVE_NEITHER
}
Map migOps(Map row) {
Map out = [:]
boolean cloned = row.haiId != null && !row.haiMissing
Map rb = row.rebuild
boolean held = cloned && row.haiState == 'held'
List blocks = ((List) (row.warnings ?: [])).findAll { ((Map) it).blocking == true }
out.clone = !cloned && row.unpairedHaiId != null
? migOp(false, 'HAI already has a clone of this rule, but no longer has it paired with this rule. Open it in the editor rather than cloning again.')
: (!cloned || held) && !blocks.isEmpty()
? migOp(false, blocks.collect { ((Map) it).message }.join(' '))
: held
? migOp(true, null)
: cloned
? migOp(false, 'There is already an HAI copy of this rule. Delete it in the editor before making another.')
: (rb == null
? migOp(false, ((Map) row.conditions)?.ok == false && ((Map) row.conditions).message
? (((Map) row.conditions).message as String)
: row.amUninstalled == true
? 'Automation Map is not installed. Install it and scan to copy rules.'
: row.unread == true
? 'Not read yet: Automation Map has not read this rule, so HAI cannot say whether it can be copied. Scan in Automation Map, then reload.'
: row.decoded == true && row.verdict in ['blocked', 'unassessed'] && ((List) (row.verdictReasons ?: []))
? (((List) row.verdictReasons)[0] as String)
: 'HAI has not read what this rule does yet, so it cannot say whether it can be copied.')
: (rb.ok == true
? migOp(true, null)
: migOp(false, (rb.message as String) ?: 'This rule cannot be rebuilt as an HAI rule.')))
Map off = ((List) (row.warnings ?: [])).find { ((Map) it).kind == 'disabled' }
Map vars = ((List) (row.warnings ?: [])).find { ((Map) it).kind == 'variables' }
out.switchOver = cloned && row.rmDisabled == true && row.live != MIG_LIVE_HAI
? migOp(false, 'The Rule Machine rule is disabled, so it is not running and Switch over cannot pause it. Enable it in Apps first, or start the HAI copy in the editor.')
: cloned && off != null && row.live != MIG_LIVE_HAI
? migOp(false, ("Enable ${((List) off.names).join(', ')} in Devices first. Switching over would pause the Rule Machine " +
'rule for a copy that cannot start.').toString())
: cloned && vars != null && row.live != MIG_LIVE_HAI
? migOp(false, vars.message as String)
: cloned && row.live == MIG_LIVE_HAI
? migOp(false, 'The HAI copy is already the one running.')
: cloned
? migOp(true, null)
: migOp(false, row.haiMissing == true
? 'The HAI copy this rule was paired with is gone, so there is no HAI copy to switch to. Copy it again first.'
: 'There is no HAI copy of this rule to switch to yet.')
out.switchBack = cloned && row.rmPaused == null
? migOp(false, 'Whether the Rule Machine rule is paused was not checked, so there may be nothing to switch back to. Reload the page.')
: cloned && row.rmDisabled == true
? migOp(false, 'The Rule Machine rule is disabled, so switching back would not start it. Enable it in Apps.')
: cloned && row.rmStopped == true
? migOp(false, 'The Rule Machine rule is stopped, not paused, so switching back would not start it. Start it in Rule Machine.')
: cloned
? migOp(row.rmPaused as boolean, (row.rmPaused as boolean) ? null : 'The Rule Machine rule is already running, so there is nothing to switch back to.')
: row.haiMissing == true && row.rmPaused == true
? migOp(false, 'The HAI copy this rule was paired with is gone and the Rule Machine rule is still paused, so neither is running. Resume it in Rule Machine.')
: row.haiMissing == true
? migOp(false, 'The HAI copy this rule was paired with is gone, so there is nothing to switch back from.')
: migOp(false, 'There is no HAI copy of this rule, so nothing was switched over.')
out.deleteClone = held
? migOp(true, null)
: cloned && (row.phase == 'switched' || row.live == MIG_LIVE_HAI)
? migOp(false, 'The HAI copy is the one doing this rule\'s job. Switch back first, then delete the copy.')
: cloned
? migOp(true, null)
: migOp(false, row.haiMissing == true ? 'The HAI copy this rule was paired with has already been deleted.' : 'There is no HAI copy of this rule.')
boolean drifted = ((List) (row.warnings ?: [])).any { ((Map) it).kind == 'drift' }
out.recopy = !cloned
? migOp(false, 'There is no HAI copy of this rule to update.')
: held
? migOp(false, 'The HAI copy is held, not on the hub. Clone it again instead.')
: !drifted
? migOp(false, 'The HAI copy already matches the Rule Machine rule.')
: !blocks.isEmpty()
? migOp(false, blocks.collect { ((Map) it).message }.join(' '))
: rb?.ok != true
? migOp(false, ((rb?.message ?: ((Map) row.conditions)?.message) ?: 'The Rule Machine rule as it is now cannot be rebuilt as an HAI rule.') as String)
: migOp(true, null)
out.deleteOriginal = migOp(false, 'HAI never deletes a Rule Machine rule. Open the rule in Rule Machine and delete it there when you are ready.')
out.markTested = !cloned
? migOp(false, 'There is no HAI copy of this rule to test yet.')
: held
? migOp(false, 'This copy is held, not on the hub, so it cannot be tested there yet.')
: row.testedAt != null
? migOp(false, 'This copy is already marked as tested.')
: row.dryRunAt == null
? migOp(false, 'Run the dry run first. Mark it tested once the dry run passes and you have tried it for real.')
: row.dryRunOk != true
? migOp(false, 'The last dry run of this copy found a problem. Run it again and mark it tested once it passes.')
: migOp(true, null)
return out
}
Map migOp(boolean available, String why) {
return available ? [available: true] : [available: false, why: why]
}
Map migApply(Map row, String op, Map plat) {
if (!MIG_OPS.containsKey(op)) {
return [ok: false, code: 'MIGRATION_NO_SUCH_OP', message: 'There is no such migration step.']
}
Map can = ((Map) (row.ops ?: migOps(row))).get(op)
if (can?.available != true) {
return [ok: false, code: 'MIGRATION_UNAVAILABLE', message: can?.why as String, op: op]
}
if (op == 'switchOver') return migSwitch(row, plat, true)
if (op == 'switchBack') return migSwitch(row, plat, false)
if (op == 'clone') return migClone(row, plat)
if (op == 'deleteClone') return migDeleteClone(row, plat)
if (op == 'recopy') return migRecopy(row, plat)
if (op == 'markTested') {
String by = ((row.testedBy ?: '') as String).trim().take(40)
return [ok: true, op: op, testedAt: migNow(plat), testedBy: by ?: 'you',
message: 'Recorded: tested in real life and it works. Switch over when you are ready.']
}
return [ok: false, code: 'MIGRATION_UNAVAILABLE', message: 'That step is not built yet.', op: op]
}
Map migClone(Map row, Map plat) {
Map made = migCall(plat, 'rebuildRule', [rmId: row.rmId, upgrades: (row.upgrades instanceof List) ? row.upgrades : []])
if (made?.ok != true) {
return [ok: false, op: 'clone', code: (made?.code as String) ?: 'MIGRATION_REBUILD',
message: (made?.message as String) ?: 'HAI could not rebuild this rule just now.',
phase: 'rebuild']
}
if (made.hubPower != null && made.hubPowerChosen != true) {
return [ok: false, op: 'clone', code: 'MIGRATION_HUB_POWER', phase: 'rebuild',
message: 'Not copied: this rule reboots or shuts down your hub. Open its row and tick "Copy it anyway" ' +
'if you want the HAI copy to do the same, then press Copy.']
}
made.doc = migDropNullFields(made.doc)
Map kept = migCall(plat, 'importRule', [doc: made.doc])
if (kept?.ok != true) {
return [ok: false, op: 'clone', code: (kept?.code as String) ?: 'MIGRATION_IMPORT',
message: (kept?.message as String) ?: 'The copy was built but HAI could not keep it.',
phase: 'import']
}
List skipped = (made.skipped ?: [])
String note = skipped.isEmpty() ? '' :
(" ${skipped.size()} action${skipped.size() == 1 ? ' that is' : 's that are'} turned off in Rule " +
'Machine were left out, which is what Rule Machine does with them too.').toString()
Map stopped = plat?.containsKey('activateStopped') ? migCall(plat, 'activateStopped', [candidateId: kept.candidateId]) : null
boolean unconfirmed = stopped != null && stopped.ok != true && stopped.unconfirmed == true
boolean refused = stopped != null && stopped.ok != true && !unconfirmed
if (refused) {
try { migCall(plat, 'haiRuleOp', [ruleId: made.doc?.id, op: 'remove']) } catch (Exception ignored) { }
List renames = stopped.renames instanceof List ? stopped.renames : []
String offer = renames.isEmpty() ? '' : (' ' + renames.collect { Map n ->
"${n.device} no longer offers ${n.from}; it now offers ${n.to}".toString() }.join('; ') +
'. Tick "Use the new name" on the row and clone again.')
String why = (stopped.message ?: stopped.code ?: 'the hub refused the copy') as String
Map kept2 = null
try { kept2 = plat?.containsKey('keepDraft') ? migCall(plat, 'keepDraft', [doc: made.doc, why: why]) : null } catch (Exception ignored) { kept2 = null }
if (kept2?.ok == true) {
return [ok: false, flagged: true, op: 'clone', code: 'MIGRATION_FLAGGED', phase: 'activate', renames: renames,
message: ("Cloned as a draft to check, not on the hub: ${why}. It is in the editor's Drafts, marked Needs fixing." + offer).toString()]
}
return [ok: false, op: 'clone', code: (stopped.code as String) ?: 'MIGRATION_REFUSED', phase: 'activate', renames: renames,
message: ('Not cloned: ' + why + offer).toString()]
}
String held = refused ?
(" It is held for review rather than set up on the hub (${stopped.message ?: stopped.code ?: 'no reason given'}); " +
'Switch over starts it.').toString() : ''
String pending = unconfirmed ?
(' It is being set up on the hub, stopped; this page reads it again in a few seconds. If it does not ' +
'show as stopped then, Copy again.') : ''
Map src = made.decodeSource instanceof Map ? made.decodeSource : null
String readAt = src == null ? null : migLater(src.writtenAt as String, src.scanAt as String)
String from = src == null ? '' :
(" It reflects ${src.channel == 'dev' ? 'the Dev' : src.channel == 'production' ? 'the production' : 'the'} " +
"Automation Map's reading of this rule, made ${migAgeWords(readAt, migNow(plat))}; if the rule is edited " +
'in Rule Machine later, HAI updates the copy after Automation Map\'s next scan.').toString()
return [ok: true, op: 'clone', phase: 'cloned', candidateId: kept.candidateId, haiId: made.doc?.id, rmPrint: row.rmPrint,
skipped: skipped, stopped: stopped == null ? null : stopped.ok == true, unconfirmed: unconfirmed,
heldReason: refused ? ((stopped.message ?: stopped.code ?: 'no reason given') as String) : null,
decodeChannel: src?.channel, decodeReadAt: readAt,
message: ("A copy was made. It is not running: the Rule Machine rule is still the one in charge " +
'until you switch over.' + held + pending + note + from).toString()]
}
Map migRecopy(Map row, Map plat) {
Map made = migCall(plat, 'rebuildRule', [rmId: row.rmId, upgrades: (row.upgrades instanceof List) ? row.upgrades : []])
if (made?.ok != true) {
return [ok: false, op: 'recopy', code: (made?.code as String) ?: 'MIGRATION_REBUILD',
message: ('The copy was not updated: ' + ((made?.message as String) ?: 'HAI could not rebuild this rule just now.')).toString()]
}
if (made.hubPower != null && made.hubPowerChosen != true) {
return [ok: false, op: 'recopy', code: 'MIGRATION_HUB_POWER',
message: 'The copy was not updated: the rule now reboots or shuts down your hub, so HAI asks first. Delete the copy and clone it again with "Copy it anyway" ticked if you want that.']
}
made.doc = migDropNullFields(made.doc)
Map kept = migCall(plat, 'importRule', [doc: made.doc])
if (kept?.ok != true) {
return [ok: false, op: 'recopy', code: (kept?.code as String) ?: 'MIGRATION_IMPORT',
message: ('The copy was not updated: ' + ((kept?.message as String) ?: 'HAI could not keep the new copy.')).toString()]
}
boolean trial = row.phase != 'switched' && row.live != MIG_LIVE_HAI && row.haiState != 'active'
Map put = migCall(plat, 'activateStopped', [candidateId: kept.candidateId, watch: trial])
if (put?.ok != true && put?.code == 'ALREADY_ACTIVE') {
return [ok: true, op: 'recopy', haiId: made.doc?.id, rmPrint: row.rmPrint, outcome: 'unchanged',
message: 'The Rule Machine change does not change what the copy does, so the copy stays as it is.']
}
boolean unconfirmed = put != null && put.ok != true && put.unconfirmed == true
if (put == null || (put.ok != true && !unconfirmed)) {
String why = put?.refused instanceof Map ? migRefusalWords((Map) put.refused, put.doc) : ((put?.message ?: put?.code ?: 'the hub refused it') as String)
return [ok: false, op: 'recopy', code: (put?.code as String) ?: 'MIGRATION_REFUSED',
message: ("The copy was not updated, so it still does what the rule used to: ${why.replaceAll(/[.\s]+$/, '')}.").toString()]
}
return [ok: true, op: 'recopy', haiId: made.doc?.id, rmPrint: row.rmPrint, outcome: trial ? 'checking' : 'running',
unconfirmed: unconfirmed,
message: (trial
? 'The copy is updated from the Rule Machine rule as it is now. It is still stopped, and it checks itself against Rule Machine\'s runs until it has matched three times.'
: 'The copy is updated from the Rule Machine rule as it is now, and it keeps running.') +
(unconfirmed ? ' It is being set up on the hub; this page reads it again in a few seconds.' : '')]
}
List migDriftDue(Map pairs, Map detail, Map recopies = null) {
if (detail?.ok != true || !(detail.rules instanceof List) || !pairs) return []
Map byId = [:]
((List) detail.rules).each { Object o ->
String id = (o instanceof Map ? ((Map) o).id : null) as String
if (id != null) byId.put(id.startsWith('a') ? id.substring(1) : id, o)
}
List out = []
pairs.each { Object k, Object v ->
Map p = v instanceof Map ? v : null
if (p?.haiRuleId == null || !p.rmPrint) return
String rmId = ((p.rmId ?: k) as String)
Map dRule = byId.get(rmId.startsWith('a') ? rmId.substring(1) : rmId)
if (dRule == null) return
String print = migPrint(dRule)
if (print == null || print == p.rmPrint) return
Map last = ((recopies ?: [:]).get(rmId))
if (last != null && last.outcome in ['failed', 'edited'] && last.print == print) return
out << rmId
}
return out
}
String migRecopyLine(Map rec, TimeZone tz) {
if (!(rec?.at instanceof Number)) return null
java.text.SimpleDateFormat t = new java.text.SimpleDateFormat('HH:mm')
java.text.SimpleDateFormat d = new java.text.SimpleDateFormat('d MMM yyyy')
t.setTimeZone(tz ?: TimeZone.getTimeZone('UTC'))
d.setTimeZone(tz ?: TimeZone.getTimeZone('UTC'))
Date at = new Date(rec.at as long)
String when = "at ${t.format(at)} on ${d.format(at)}".toString()
String why = rec.why ? ((rec.why as String).replaceAll(/[.\s]+$/, '')) : null
switch (rec.outcome) {
case 'checking': return "Updated from Rule Machine ${when}; checking against Rule Machine".toString()
case 'matched': return "Updated from Rule Machine ${when}; matched".toString()
case 'differed': return "Updated from Rule Machine ${when}; did not match: ${why ?: 'see its runs'}".toString()
case 'unchecked': return "Updated from Rule Machine ${when}; cannot be checked against Rule Machine${why ? ': ' + why : ''}".toString()
case 'running': return "Updated from Rule Machine ${when}; running on HAI".toString()
case 'unchanged': return "Checked against Rule Machine ${when}; the change does not change what the copy does".toString()
case 'edited': return "Rule Machine changed (seen ${when}), but the copy was changed in the editor, so HAI did not replace it. Update the clone to bring it up to date".toString()
case 'failed': return "Rule Machine changed (seen ${when}), and HAI could not update the copy: ${why ?: 'no reason given'}".toString()
}
return null
}
String migRefusalWords(Map out, Map doc) {
List found = out?.refusals instanceof List ? out.refusals : []
if (found.isEmpty()) return ((out?.message ?: out?.code) ?: 'no reason given') as String
Map names = [:]
((Map) (doc?.refs instanceof Map ? doc.refs : [:])).values().each { Object ro ->
if (ro instanceof Map && ((Map) ro).kind == 'device' && ((Map) ro).id != null) {
Map r = ro
names.put(rtBareId(r.id), (r.name ?: r.id) as String)
}
}
List notSelected = []
List other = []
found.each { Object fo ->
Map f = fo
String m = (f.message ?: '') as String
if (f.code == 'RUNTIME_DEVICE_NOT_AUTHORISED') {
String id = names.keySet().find { m.contains("device ${it} ".toString()) } as String
notSelected << (id == null ? 'a device' : names.get(id))
} else if (m) {
other << m
}
}
List parts = []
if (!notSelected.isEmpty()) {
parts << ("${notSelected.size() == 1 ? 'This device is' : 'These devices are'} not selected for HAI Engine: " +
"${notSelected.unique().join(', ')}. Select ${notSelected.size() == 1 ? 'it' : 'them'} in HAI Engine's devices, then copy again").toString()
}
parts.addAll(other.take(3))
if (other.size() > 3) parts << "and ${other.size() - 3} more".toString()
return parts.join('; ')
}
Object migDropNullFields(Object v) {
if (v instanceof Map) {
Map out = [:]
((Map) v).each { k, x -> if (x != null) out.put(k, migDropNullFields(x)) }
return out
}
if (v instanceof List) return ((List) v).collect { migDropNullFields(it) }
return v
}
Map migSwitch(Map row, Map plat, boolean toHai) {
String op = toHai ? 'switchOver' : 'switchBack'
if (!toHai && row.rmWasPaused == true) {
Map off = migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'disable'])
if (off?.ok != true) return [ok: false, code: 'MIGRATION_HAI_REFUSED', op: op, message: off?.message ?: 'The HAI copy could not be stopped.']
return [ok: true, op: op, phase: 'reverted', confirmed: true, rmWasPaused: true,
message: 'Switched back: the HAI copy is stopped. The Rule Machine rule was already paused before Switch over, so it stays paused.']
}
Map first = toHai
? migCall(plat, 'rmAction', [ids: [row.rmId], action: 'pauseRule'])
: migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'disable'])
if (first?.ok != true) {
return [ok: false, code: toHai ? 'MIGRATION_RM_REFUSED' : 'MIGRATION_HAI_REFUSED',
op: op, message: first?.message ?: 'The active rule could not be stopped.']
}
if (toHai) {
Map seen = migConfirmPaused(plat, row.rmId)
if (seen.paused != true) {
try { migCall(plat, 'rmAction', [ids: [row.rmId], action: 'resumeRule']) } catch (Exception ignored) { }
return [ok: false, code: 'MIGRATION_RM_NOT_CONFIRMED', op: op, confirmed: false,
message: ("Rule Machine was asked to pause ${row.rmName ?: row.rmId} and it could not be " +
"confirmed as paused${seen.why ? ': ' + seen.why : ''}. HAI was NOT started, so the " +
'Rule Machine rule is the one still running. Check it and try again.').toString()]
}
}
String pbNote = toHai ? migCarryPrivateBoolean(row, plat) : ''
Map second = toHai
? migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'enable'])
: migCall(plat, 'rmAction', [ids: [row.rmId], action: 'resumeRule'])
if (second?.ok != true) {
Map back = null
try {
back = toHai ? migCall(plat, 'rmAction', [ids: [row.rmId], action: 'resumeRule'])
: migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'enable'])
} catch (Exception ignored) { back = null }
String kept = back?.ok == true
? " The ${toHai ? 'Rule Machine rule' : 'HAI copy'} was started again, so it is the one running."
: ' Both copies may now be inactive; check their actual states before retrying.'
return [ok: false, code: 'MIGRATION_HALF_DONE', op: op, restored: back?.ok == true,
message: "The active rule was stopped, but its replacement did not start: ${second?.message ?: 'unknown error'}.${kept}".toString()]
}
if (toHai) {
boolean started = second?.unconfirmed != true
return [ok: true, op: op, phase: 'switched', confirmed: started, rmWasPaused: row.rmPaused == true,
message: (started ? 'Switched over: the Rule Machine rule is paused and the HAI copy is running.'
: 'Switched over: the Rule Machine rule is paused and the HAI copy is starting; the hub has not yet confirmed it is running. Read the row again in a moment.') + pbNote]
}
Map back = migConfirmPaused(plat, row.rmId, MIG_CONFIRM_TRIES, false)
boolean running = back.paused == false
return [ok: true, op: op, phase: 'reverted', confirmed: running, pending: !running,
message: running ? 'Switched back: the HAI copy is stopped and the Rule Machine rule is running again.'
: ("Switched back: the HAI copy is stopped and Rule Machine was asked to resume " +
"${row.rmName ?: row.rmId}, but it is not yet confirmed as running" +
"${back.why ? ': ' + back.why : ''}. Read the row again in a moment.").toString()]
}
String migCarryPrivateBoolean(Map row, Map plat) {
Closure read = (Closure) (plat ?: [:]).get('rmPrivateBoolean')
if (read == null) return ''
Object v = null
try { v = read(row.rmId) } catch (Exception e) { v = null }
if (!(v instanceof Boolean)) {
return " Rule Machine's private boolean for this rule could not be read, so the HAI copy keeps its own."
}
Map set = migCall(plat, 'setBoolean', [ruleId: row.haiId, value: v])
return set?.ok == true ? '' :
(" The HAI copy's private boolean could not be set to ${v} as Rule Machine had it" +
(set?.message ? ": ${set.message}" : '') + '.').toString()
}
Boolean migRmPausedFrom(Object status) {
Object rows = status instanceof Map ? ((Map) status).appState : null
if (!(rows instanceof List)) return null
Map row = ((List) rows).find { it instanceof Map && ((Map) it).name == 'paused' }
return row == null ? Boolean.FALSE : (row.value == true || row.value == 'true')
}
Boolean migPrivateBooleanFrom(Object status) {
Object rows = status instanceof Map ? ((Map) status).appState : null
if (!(rows instanceof List)) return null
Map row = ((List) rows).find { it instanceof Map && ((Map) it).name == 'private' }
if (row == null) return null
Object v = row.value
return v == true || v == 'true' ? Boolean.TRUE : v == false || v == 'false' ? Boolean.FALSE : null
}
Map migDeleteClone(Map row, Map plat) {
if (row.haiState == 'active') {
Map off = migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'disable'])
if (off?.ok != true) {
return [ok: false, code: 'MIGRATION_HAI_REFUSED', op: 'deleteClone',
message: ('The HAI copy could not be stopped, so it was not deleted' + (off?.message ? ": ${off.message}" : '.')).toString()]
}
}
Map gone = migCall(plat, 'haiRuleOp', [ruleId: row.haiId, op: 'remove'])
if (gone?.ok != true) {
return [ok: false, code: 'MIGRATION_HAI_REFUSED', op: 'deleteClone',
message: ('The HAI copy was not deleted' + (gone?.message ? ": ${gone.message}" : '.')).toString()]
}
return [ok: true, op: 'deleteClone', phase: 'none', message: 'The HAI copy is deleted. The Rule Machine rule is unchanged.']
}
Map migConfirmPaused(Map plat, Object rmId, int tries = MIG_CONFIRM_TRIES, boolean want = true) {
Closure c = (Closure) (plat ?: [:]).get('rmPausedNow')
if (c == null) return [paused: null, why: 'this build cannot read Rule Machine\'s state']
String why = null
for (int i = 0; i < Math.max(1, tries); i++) {
try {
Object r = c(rmId)
if (r == want) return [paused: want, attempts: i + 1]
if (r == null) why = 'the hub did not say'
else why = want ? 'it still reports as running' : 'it still reports as paused'
} catch (Exception e) {
why = e.message as String
}
if (i + 1 < Math.max(1, tries)) migPause(plat, MIG_CONFIRM_GAP_MS)
}
return [paused: want ? false : null, why: why, attempts: Math.max(1, tries)]
}
void migPause(Map plat, long ms) {
Closure c = (Closure) (plat ?: [:]).get('pauseFor')
if (c != null) { try { c(ms) } catch (Exception ignored) { } }
}
long migNow(Map plat) {
Closure c = (Closure) (plat ?: [:]).get('now')
if (c != null) { try { return c(null) as long } catch (Exception ignored) { } }
return new Date().getTime()
}
Map migCall(Map plat, String name, Map arg) {
Closure c = (Closure) (plat ?: [:]).get(name)
if (c == null) return [ok: false, message: "this build has no ${name}".toString()]
try {
Object r = c(arg)
return r instanceof Map ? r : [ok: false, message: "${name} gave no answer HAI could read".toString()]
} catch (Exception e) {
return [ok: false, message: e.message as String]
}
}
String migrationPageChecked(byte[] b) {
if (b == null) {
return migrationPageProblem("The migration page (${MIGRATION_PAGE_FILE}) is not in the hub's File Manager. Repair HAI in Hubitat Package Manager, or deploy the HAI Migration app, which puts it there.")
}
String h = java.security.MessageDigest.getInstance("SHA-256").digest(b).collect { String.format('%02x', it) }.join('')
if (h != MIGRATION_PAGE_SHA256) {
return migrationPageProblem("The migration page in the hub's File Manager is from a different version of HAI than this HAI Migration app. They are updated together: repair HAI in Hubitat Package Manager, or deploy the HAI Migration app again.")
}
return new String(b, 'UTF-8')
}
String migrationPageProblem(String why) {
return ('<!doctype html><html lang="en"><head><meta charset="utf-8"><title>HAI migration</title></head>' +
'<body style="font-family:sans-serif;padding:24px"><h1>The migration page cannot open</h1><p>' + why + '</p></body></html>').toString()
}
Map migState(List rmRows, Collection pausedIds, Map pairs, Map haiRules,
Map decode = null, Collection known = null, Long nowMs = null, Map detail = null,
Collection allowed = null, Map limits = null, Collection checkedIds = null,
Collection stoppedIds = null, Collection disabledIds = null, Collection onlyIds = null, Map timing = null) {
List rows = migRows(rmRows, pausedIds, pairs, haiRules, decode, known, detail, allowed, limits, checkedIds, stoppedIds,
disabledIds, onlyIds, timing)
long tOrder = migClock()
Map prov = migProvider(decode, nowMs)
Map order = detail?.rules == null ? null : migOrder((List) detail.rules)
migTime(timing, 'order', tOrder, 0)
List notes = []
notes << prov.note
if (rows.isEmpty()) {
notes << 'No Rule Machine rules were found on this hub. If Rule Machine is installed, HAI may not be allowed to ask it for the list.'
} else {
notes << 'Open a rule to copy it into HAI. The copy is set up stopped; Switch over pauses the Rule Machine rule and starts the copy, and Switch back reverses it.'
}
int stale = rows.count { it.haiMissing } as int
if (stale > 0) {
notes << "${stale} rule${stale == 1 ? '' : 's'} here point at an HAI copy that no longer exists. Nothing was lost on the Rule Machine side.".toString()
}
List both = rows.findAll { it.live == MIG_LIVE_BOTH }
if (both) {
notes << "Both copies are running for: ${both*.rmName.join(', ')}. Two rules doing one job will both act.".toString()
}
List none = rows.findAll { it.live == MIG_LIVE_NEITHER }
if (none) {
List midSwitch = none.findAll { it.phase == 'switched' }
notes << ((midSwitch.isEmpty()
? "Neither copy is running for: ${none*.rmName.join(', ')}. Whatever those rules used to do, nothing is doing now."
: "A switch did not finish for: ${midSwitch*.rmName.join(', ')}. Rule Machine is paused and the HAI copy is not running, so nothing is doing that rule's job. Switch back to Rule Machine, or start the HAI copy.").toString())
}
if (order != null) {
Map roundOf = [:]
((List) order.layers).eachWithIndex { Object lo, int i ->
((List) lo).each { Object e -> roundOf.put(((Map) e).rmId as String, i + 1) }
}
Set looped = ((List) order.blocked).findAll { ((Map) it).inLoop == true }.collect { ((Map) it).rmId as String } as Set
Set waiting = ((List) order.blocked).findAll { ((Map) it).inLoop != true }.collect { ((Map) it).rmId as String } as Set
rows.each { Object ro ->
Map row = ro
row.round = roundOf.get(row.rmId as String)
row.inLoop = looped.contains(row.rmId as String)
row.waitsOnLoop = waiting.contains(row.rmId as String)
}
if (((List) order.layers).size() > 1 || !((List) order.blocked).isEmpty()) notes << (order.message as String)
}
long tPlan = migClock()
Map plan = onlyIds == null ? migPlan(rows, order) : null
migTime(timing, 'plan', tPlan, 0)
if (onlyIds != null) {
Set only = ((Collection) onlyIds).collect { it.toString() } as Set
rows = rows.findAll { only.contains(((Map) it).rmId as String) }
}
return [ok: true, rows: rows, notes: notes, provider: prov, order: order, plan: plan]
}
@Field static final int MIG_BATCH_MAX = 6
Map migApplyMany(List rows, String op, Map plat, int max = MIG_BATCH_MAX) {
List all = (rows ?: []) as List
int take = Math.max(1, max)
List batch = all.size() > take ? all.subList(0, take) : all
List rest = all.size() > take ? all.subList(take, all.size()) : []
List done = []
List failed = []
batch.each { Object ro ->
Map row = ro
Map r
try {
r = migApply(row, op, plat)
} catch (Exception e) {
r = [ok: false, code: 'MIGRATION_THREW', message: e.message as String]
}
Map entry = [rmId: row.rmId, rmName: row.rmName, ok: r?.ok == true,
code: r?.code, message: r?.message, phase: r?.phase, haiId: r?.haiId, heldReason: r?.heldReason, rmPrint: r?.rmPrint,
testedAt: r?.testedAt, testedBy: r?.testedBy, renames: r?.renames, flagged: r?.flagged]
if (entry.ok) done << entry else failed << entry
}
List notAttempted = rest.collect { Object ro ->
Map row = ro
return [rmId: row.rmId, rmName: row.rmName, ok: false, code: 'MIGRATION_NOT_ATTEMPTED',
message: 'This rule was not reached in this batch. Run it again to continue.']
}
boolean everything = failed.isEmpty() && notAttempted.isEmpty()
return [ok: everything, op: op,
done: done, failed: failed, notAttempted: notAttempted,
remaining: rest,
message: migBatchWords(op, done, failed, notAttempted)]
}
String migBatchWords(String op, List done, List failed, List notAttempted) {
String what = op == 'switchOver' ? 'switched to HAI' : (op == 'switchBack' ? 'switched back to Rule Machine' :
(op == 'clone' ? 'copied to HAI, not running yet' : (op == 'markTested' ? 'marked as tested' : op)))
if (failed.isEmpty() && notAttempted.isEmpty()) {
return done.isEmpty() ? 'Nothing was selected.'
: "${done.size()} rule${done.size() == 1 ? '' : 's'} ${what}.".toString()
}
List parts = []
if (!done.isEmpty()) parts << "${done.size()} ${what}: ${done*.rmName.findAll { it }.join(', ')}".toString()
if (!failed.isEmpty()) {
parts << ("${failed.size()} did not: ${failed*.rmName.findAll { it }.join(', ')}. Check those on " +
'the hub before doing anything else with them.').toString()
}
if (!notAttempted.isEmpty()) {
parts << "${notAttempted.size()} not reached yet: ${notAttempted*.rmName.findAll { it }.join(', ')}. Run it again to continue.".toString()
}
return parts.join(' ')
}
Map migOrder(List detailRules) {
List rules = (detailRules ?: []) as List
Set ids = rules.collect { String id = ((Map) it).id as String; id?.startsWith('a') ? id.substring(1) : id } as Set
Map names = [:]
rules.each { Object ro ->
Map r = ro
String id = (r.id as String)
names.put(id?.startsWith('a') ? id.substring(1) : id, (r.name as String) ?: id)
}
Map commands = [:]
Map commandedBy = [:]
ids.each { commands.put(it, [] as Set); commandedBy.put(it, 0) }
rules.each { Object ro ->
Map r = ro
String id = (r.id as String)
String me = id?.startsWith('a') ? id.substring(1) : id
((List) (r.steps ?: [])).each { Object so ->
((List) (((Map) so).ruleTargets ?: [])).each { Object t ->
String target = t as String
if (target?.startsWith('a')) target = target.substring(1)
if (target == me || !ids.contains(target)) return
if (((Set) commands[me]).add(target)) commandedBy.put(target, ((commandedBy[target] ?: 0) as int) + 1)
}
}
}
List layers = []
Set placed = [] as Set
List ready = ids.findAll { ((commandedBy[it] ?: 0) as int) == 0 }.sort()
while (!ready.isEmpty()) {
layers << ready.collect { [rmId: it, rmName: names[it]] }
placed.addAll(ready)
Set next = [] as Set
ready.each { Object x ->
((Set) commands[x]).each { Object y ->
int left = ((commandedBy[y] ?: 0) as int) - 1
commandedBy.put(y, left)
if (left == 0) next << y
}
}
ready = next.toList().sort()
}
Set unplaced = ids.findAll { !placed.contains(it) } as Set
List blocked = unplaced.toList().sort().collect { String id ->
[rmId: id, rmName: names[id], inLoop: migReachesItself(id, commands, unplaced)]
}
boolean anyCommands = commands.values().any { !((Set) it).isEmpty() }
Map links = [:]
commands.each { Object caller, Object targets ->
((Set) targets).each { Object t ->
Map a = (links[caller] ?: (links[caller] = [commands: [], commandedBy: []]))
Map b = (links[t] ?: (links[t] = [commands: [], commandedBy: []]))
((List) a.commands) << t
((List) b.commandedBy) << caller
}
}
links.values().each { Object v -> ((Map) v).commands = ((List) ((Map) v).commands).sort(); ((Map) v).commandedBy = ((List) ((Map) v).commandedBy).sort() }
return [layers: layers, blocked: blocked, links: links,
message: migOrderWords(layers, blocked, anyCommands)]
}
boolean migReachesItself(String id, Map commands, Set unplaced) {
Set seen = [] as Set
List todo = ((Set) commands[id]).findAll { unplaced.contains(it) }.toList()
while (!todo.isEmpty()) {
String x = todo.remove(todo.size() - 1) as String
if (x == id) return true
if (!seen.add(x)) continue
todo.addAll(((Set) commands[x]).findAll { unplaced.contains(it) })
}
return false
}
String migOrderWords(List layers, List blocked, boolean anyCommands) {
if (layers.isEmpty() && blocked.isEmpty()) return 'There are no rules to order.'
List parts = []
if (!anyCommands) {
parts << 'No rule on this hub commands another, so they can be migrated in any order.'
} else if (layers.size() == 1) {
int n = ((List) layers[0]).size()
parts << ("${n} rule${n == 1 ? '' : 's'} can be migrated in any order.").toString()
} else if (layers.size() > 1) {
parts << ("Migrate in ${layers.size()} rounds: ${layers.collect { ((List) it).size() }.join(', then ')} rules. " +
'Each round only depends on the ones before it, so you can stop after any of them and nothing ' +
'is left half-migrated.').toString()
}
List looped = blocked.findAll { ((Map) it).inLoop == true }
List waiting = blocked.findAll { ((Map) it).inLoop != true }
if (!looped.isEmpty()) {
parts << ("${looped.size()} rules command each other in a loop " +
"(${looped.take(4)*.rmName.join(', ')}), so no order is safe for them one at a time: " +
'whichever moves first, the other goes on commanding a paused copy.').toString()
}
if (!waiting.isEmpty()) {
parts << ("${waiting.size()} more rule${waiting.size() == 1 ? ' is' : 's are'} commanded by a rule in that loop " +
"(${waiting.take(4)*.rmName.join(', ')}), so ${waiting.size() == 1 ? 'it waits' : 'they wait'} until the loop is resolved.").toString()
}
return parts.join(' ')
}
Map migRecord(Map pairs, String rmId, String rmName, Map result, long now) {
Map all = new LinkedHashMap((pairs ?: [:]))
if (result?.op == 'deleteClone' && result.ok == true) { all.remove(rmId); return all }
Map row = new LinkedHashMap((Map) (all.get(rmId) ?: [rmId: rmId]))
row.rmName = rmName
if (result?.phase != null) row.phase = result.phase
if (result?.haiId != null) row.haiRuleId = result.haiId as String
if (result?.op == 'clone') { if (result.heldReason) row.heldReason = result.heldReason as String else row.remove('heldReason') }
if (result?.op == 'clone') { if (result.rmPrint) row.rmPrint = result.rmPrint as String else row.remove('rmPrint') }
if (result?.op == 'clone') { row.remove('testedAt'); row.remove('testedBy'); row.remove('dryRunAt'); row.remove('dryRunOk') }
if (result?.op == 'recopy' && result.ok == true) {
if (result.rmPrint) row.rmPrint = result.rmPrint as String
row.remove('testedAt'); row.remove('testedBy'); row.remove('dryRunAt'); row.remove('dryRunOk')
}
if (result?.op == 'markTested' && result.testedAt != null) { row.testedAt = result.testedAt; row.testedBy = result.testedBy }
if (result?.op == 'dryRun') { row.dryRunAt = now; row.dryRunOk = result.ok == true }
if (result?.op == 'switchOver' && result.ok == true) row.rmWasPaused = result.rmWasPaused == true
if (result?.op == 'switchBack' && result.ok == true) row.remove('rmWasPaused')
row.at = now
all.put(rmId, row)
return all
}
Map migPlan(List rows, Map order) {
List all = (rows ?: []) as List
Map byId = [:]
all.each { Object ro -> byId.put(((Map) ro).rmId as String, ro) }
List rounds = []
Set placed = [] as Set
((List) (order?.layers ?: [])).eachWithIndex { Object lo, int i ->
List ids = ((List) lo).collect { ((Map) it).rmId as String }.findAll { byId.containsKey(it) }
placed.addAll(ids)
List rs = ids.collect { byId[it] }
rounds << ([round: i + 1, rmIds: ids] + migStageCounts(rs) + [prereqs: migPrereqs(rs, null)])
}
List held = ((List) (order?.blocked ?: [])).collect { ((Map) it).rmId as String }.findAll { byId.containsKey(it) }
placed.addAll(held)
List outside = all.collect { ((Map) it).rmId as String }.findAll { !placed.contains(it) }
String print = java.security.MessageDigest.getInstance('SHA-256')
.digest(groovy.json.JsonOutput.toJson([rounds*.rmIds, held]).getBytes('UTF-8')).toList().take(6)
.collect { String.format('%02x', it) }.join('')
return [rounds: rounds, held: held, outside: outside, links: (order?.links ?: [:]),
fingerprint: print, total: all.size(), stages: migStageCounts(all), prereqs: migPrereqs(all, null)]
}
Map migStageCounts(List rows) {
int copied = 0, tested = 0, switched = 0, reverted = 0
((rows ?: []) as List).each { Object ro ->
Map r = ro
boolean has = r.haiId != null && r.haiMissing != true && r.haiState != 'held'
if (!has) return
if (r.phase == 'switched') switched++
else if (r.phase == 'reverted') reverted++
else { copied++; if (r.testedAt != null) tested++ }
}
int n = ((rows ?: []) as List).size()
return [count: n, copied: copied, tested: tested, switched: switched, reverted: reverted,
untouched: n - copied - switched - reverted]
}
Map migPrereqs(List rows, Collection ids) {
Set want = ids == null ? null : ids.collect { it.toString() } as Set
Map devices = [:], variables = [:]
List mode = []
((rows ?: []) as List).each { Object ro ->
Map r = ro
if (want != null && !want.contains(r.rmId as String)) return
((List) (r.warnings ?: [])).each { Object wo ->
Map w = wo
Map into = w.kind == 'devices' ? devices : w.kind == 'variables' ? variables : null
if (w.kind == 'mode') { if (!mode.contains(r.rmName)) mode << r.rmName; return }
if (into == null) return
((List) (w.names ?: [])).each { Object n ->
List who = (into[n as String] ?: (into[n as String] = []))
if (!who.contains(r.rmName)) who << r.rmName
}
}
}
Closure items = { Map m, String fix, String at -> m.keySet().sort().collect { String k -> [name: k, rules: m[k], fix: fix, at: at] } }
List out = items(devices, 'Select it in HAI Engine\'s devices', 'engine') +
items(variables, 'Add it to Approved hub variables in HAI Engine', 'engine') +
(mode ? [[name: 'Allow rules to change the mode', rules: mode, fix: 'Turn on Allow rules to change the mode in HAI Engine', at: 'engine']] : [])
return [items: out, devices: devices.size(), variables: variables.size(), settings: mode ? 1 : 0,
blocking: devices.size() + variables.size() + (mode ? 1 : 0)]
}
Map migRoundRows(List rows, Object round, String op) {
String want = round == null ? null : round.toString()
List take = [], skip = []
((rows ?: []) as List).each { Object ro ->
Map r = ro
if (want == null || (r.round as String) != want) {
skip << [rmId: r.rmId, rmName: r.rmName, why: "Not in round ${want}.".toString()]
return
}
Map can = ((Map) (r.ops ?: migOps(r))).get(op)
if (can?.available == true) take << r
else skip << [rmId: r.rmId, rmName: r.rmName, why: (can?.why ?: 'That step is not available on this rule.') as String]
}
return [rows: take, skipped: skip]
}
@Field static final String HAM_CONTRACT = 'ham.decode/1'
@Field static final String HAM_DETAIL_CONTRACT = 'ham.decode.detail/1'
@Field static final List HAM_SCHEMAS = [1, 2, 3, 4]
@Field static final int HAM_SCHEMA = 3
@Field static final int HAM_VOCABULARY = 2
String hamAmChannel(String channel) {
if (channel == null) return null
return channel in ['production', 'preview'] ? 'production' : 'dev'
}
String hamFileFor(String channel) {
return hamAmChannel(channel) == 'production' ? 'ham-decode.json' : 'ham-decode-dev.json'
}
String hamDetailFileFor(String channel) {
return hamAmChannel(channel) == 'production' ? 'ham-decode-detail.json' : 'ham-decode-detail-dev.json'
}
Map hamDecode(Map plat, String channel) {
return hamRead(plat, channel, HAM_CONTRACT, hamFileFor(channel))
}
Map hamDetail(Map plat, String channel) {
return hamRead(plat, channel, HAM_DETAIL_CONTRACT, hamDetailFileFor(channel))
}
boolean hamHeaderReadable(Map h, String channel, boolean detail) {
if (h == null) return false
Map inst = (h.instance instanceof Map ? h.instance : [:])
Map scan = (h.scan instanceof Map ? h.scan : [:])
return h.contract == (detail ? HAM_DETAIL_CONTRACT : HAM_CONTRACT) &&
HAM_SCHEMAS.contains(h.contractSchemaVersion as Integer) &&
((h.rmConstructVocabularyVersion as Integer) in [1, HAM_VOCABULARY]) &&
(inst.buildChannel == null || channel == null || inst.buildChannel == hamAmChannel(channel)) &&
h.ok != false && scan.status != 'failed'
}
Map hamRead(Map plat, String channel, String wantContract, String name) {
Closure read = (Closure) (plat ?: [:]).get('readLocalFile')
if (read == null) return hamNo('HAM_NO_READER', 'This build cannot read the hub\'s File Manager.')
Object raw = null
try {
raw = read(name)
} catch (Exception e) {
return hamNo('HAM_ABSENT', "Automation Map's decode (${name}) could not be read: ${e.message}".toString())
}
String text = raw == null ? null : raw.toString().trim()
if (text == null || text.isEmpty()) {
return hamNo('HAM_ABSENT', "Automation Map has not written ${name} on this hub.".toString())
}
if (!text.startsWith('{')) {
return hamNo('HAM_ABSENT', "Automation Map has not written ${name} on this hub; the hub answered with a page instead.".toString())
}
if (!text.endsWith('}')) {
return hamNo('HAM_UNREADABLE',
("Automation Map's ${name} stops part way through: it starts as JSON and never " +
'finishes. The write was cut short rather than the file being out of date, so what ' +
'is in it cannot be trusted as a whole.').toString())
}
Map doc = null
try {
doc = new groovy.json.JsonSlurper().parseText(text)
} catch (Exception e) {
return hamNo('HAM_UNREADABLE', "Automation Map's decode could not be read as JSON: ${e.message}".toString())
}
if (!(doc instanceof Map)) return hamNo('HAM_UNREADABLE', 'Automation Map\'s decode is not an object.')
if (doc.contract != wantContract) {
return hamNo('HAM_CONTRACT', ("This is ${doc.contract ?: 'an unnamed contract'}; HAI reads ${wantContract}. " +
'Automation Map and HAI need to be the same generation.').toString())
}
if (!HAM_SCHEMAS.contains(doc.contractSchemaVersion as Integer)) {
return hamNo('HAM_SCHEMA', ("Automation Map writes contract schema ${doc.contractSchemaVersion}; HAI reads ${HAM_SCHEMAS.join(' or ')}. " +
'Reading the parts that look familiar is how a field changes meaning underneath a consumer, ' +
'so none of it is read.').toString())
}
if (!((doc.rmConstructVocabularyVersion as Integer) in [1, HAM_VOCABULARY])) {
return hamNo('HAM_VOCABULARY', ("Automation Map describes Rule Machine with vocabulary ${doc.rmConstructVocabularyVersion}; " +
"HAI understands ${HAM_VOCABULARY}. The same token can mean something else between versions.").toString())
}
Map inst = (doc.instance ?: [:])
String theirs = inst.buildChannel as String
if (theirs != null && channel != null && theirs != hamAmChannel(channel)) {
return hamNo('HAM_CHANNEL', ("This decode came from the ${theirs} Automation Map and HAI is ${channel}. " +
'Both are installed on this hub and they hold different estates.').toString(),
[instance: inst])
}
if (doc.ok == false) {
String issue = doc.issue as String
return hamNo(issue == 'no-scan' ? 'HAM_NO_SCAN' : 'HAM_REFUSED',
((doc.message as String) ?: "Automation Map answered without a decode (${issue ?: 'no reason given'}).").toString(),
[instance: inst, issue: issue])
}
Map scan = (doc.scan ?: [:])
String status = scan.status as String
if (status == 'failed') {
return hamNo('HAM_SCAN_FAILED', 'Automation Map\'s last scan failed, so what it holds is not a reading of this hub.',
[instance: inst, scan: scan])
}
List rules = (doc.rules instanceof List) ? doc.rules : null
if (rules == null) return hamNo('HAM_UNREADABLE', 'Automation Map\'s decode carries no rule list.', [instance: inst, scan: scan])
if ((doc.contractSchemaVersion as Integer) >= 2 &&
(doc.complete != true || !(doc.ruleCount instanceof Number) || (doc.ruleCount as int) != rules.size())) {
return hamNo('HAM_UNREADABLE',
("Automation Map's ${name} does not end as a whole document does: " +
(doc.complete == true ? "it says ${doc.ruleCount} rules and holds ${rules.size()}." : 'its closing marker is missing.') +
' The write was cut short, so what it holds cannot be trusted as a whole.').toString(),
[instance: inst, scan: scan])
}
Object stale = scan.staleAfterSeconds
Map out = [ok: true, partial: status == 'complete-with-gaps', scanStatus: status,
generatedAt: scan.lastScanCompletedAt, instance: inst, scan: scan,
writtenAt: doc.generatedAt as String,
staleAfterSeconds: (stale instanceof Number) ? (stale as long) : null,
autoScanEnabled: scan.autoScanEnabled == true,
schema: doc.contractSchemaVersion as Integer,
hubVariables: (doc.hubVariables instanceof Map) ? doc.hubVariables : null,
rules: rules, count: rules.size()]
if ((doc.contractSchemaVersion as Integer) >= 4 && doc.disabledDevices instanceof List) {
out.disabledDevices = ((List) doc.disabledDevices).collect { it as String }
}
return out
}
Map rmDevicesNamed(Map detailRule) {
Map out = [:]
if (detailRule == null) return out
Closure take = { Object o ->
Map ops = (((Map) o).operands ?: [:])
List devs = (ops.devices instanceof List) ? ops.devices : []
if (!devs.isEmpty() && devs.every { it instanceof Map }) {
devs.each { Object d -> if (((Map) d).id != null) out.put(((Map) d).id as String, (((Map) d).name as String) ?: (((Map) d).id as String)) }
return
}
List ids = (ops.deviceIds instanceof List) ? ops.deviceIds : []
List names = devs
ids.eachWithIndex { Object id, int i ->
out.put(id as String, (i < names.size() ? names[i] as String : null) ?: (id as String))
}
}
((List) (detailRule.conditions ?: [])).each(take)
((List) (detailRule.actions ?: [])).each { Object o ->
Map ops = (((Map) o).operands ?: [:])
List holders = [ops] + ((ops.events instanceof List) ? ((List) ops.events).findAll { it instanceof Map } : [])
holders.each { Object hold ->
Map hm = hold
['devices', 'notify', 'speak'].each { String key ->
if (!(hm[key] instanceof List)) return
((List) hm[key]).each { Object d ->
if (!(d instanceof Map)) return
String id = ((Map) d).id as String
if (id != null) out.put(id, (((Map) d).name as String) ?: id)
}
}
}
}
((List) (detailRule.triggers ?: [])).each { Object o ->
Map ops = (((Map) o).operands ?: [:])
if (!(ops.devices instanceof List)) return
((List) ops.devices).each { Object d ->
if (!(d instanceof Map)) return
String id = ((Map) d).id as String
if (id != null) out.put(id, (((Map) d).name as String) ?: id)
}
}
((List) (detailRule.steps ?: [])).each { Object so ->
((List) (((Map) so).devices ?: [])).each { Object n -> out.putIfAbsent(n as String, n as String) }
}
return out
}
Object hamSettled(Object o) {
if (o instanceof Map) {
Map out = new LinkedHashMap(((Map) o).size())
((Map) o).each { Object k, Object v -> out.put(k, hamSettled(v)) }
return out
}
if (o instanceof List) {
List out = new ArrayList(((List) o).size())
((List) o).each { Object v -> out.add(hamSettled(v)) }
return out
}
return o
}
Map hamRule(Map decode, Object ruleId) {
if (decode == null || decode.ok != true) return null
String want = ruleId == null ? null : ruleId.toString().trim()
if (want == null || want.isEmpty()) return null
String bare = want.startsWith('a') ? want.substring(1) : want
String prefixed = 'a' + bare
return ((List) decode.rules).find { Object o ->
String id = ((Map) o).id as String
return id == want || id == prefixed || id == bare
}
}
Map hamCoverage(Map rule, Collection known) {
if (rule == null) return [verdict: 'unassessed', reasons: ['Automation Map holds nothing for this rule.']]
if (known == null) {
return [verdict: 'unassessed', missing: [],
reasons: ['This build of HAI cannot yet translate Rule Machine rules, so no rule has been assessed.']]
}
Set have = known as Set
List reasons = []
String engine = rule.engine as String
if (engine != null && engine != 'Rule-5.1') {
return [verdict: 'unassessed', missing: [],
reasons: ["This rule is ${engine}. Only Rule Machine 5.1 can be read, so it has not been looked at.".toString()]]
}
if (rule.hasDecodedFlow != true) {
return [verdict: 'blocked', missing: [],
reasons: ['Automation Map read this rule but could not decode what it does.']]
}
List missing = ((List) (rule.constructs ?: [])).findAll { !have.contains(it) }.sort()
if (!missing.isEmpty()) {
reasons << ("HAI has no mapping for ${missing.join(', ')}. The step is left out rather than guessed, " +
'so the rule would be incomplete.').toString()
return [verdict: 'needs-decision', missing: missing, reasons: reasons]
}
if (rule.status == 'paused') reasons << 'This rule is paused in Rule Machine, so it is not running now.'
if (rule.status == 'inert') reasons << 'Rule Machine holds this rule but nothing can trigger it.'
reasons << 'Every construct in this rule has a mapping in HAI.'
return [verdict: 'ready', missing: [], reasons: reasons]
}
@Field static final Map HAM_HARD = [
waiting: ['action:getDelay', 'action:getWaitEvents', 'action:getWaitRule', 'structure:actionDelay'],
shared : ['action:getSetVariable', 'condition:Variable', 'trigger:Variable',
'action:getSetPrivateBoolean', 'condition:Private Boolean'],
reaches: ['action:getRuleActions', 'action:getPauseResumeRules', 'action:getStopActions'],
branch : ['action:getIfThen', 'action:getElseIf', 'action:getElse'],
capture: ['action:getCapture', 'action:getRestore'],
]
@Field static final Map HAM_WEIGHT = [waiting: 3, shared: 3, reaches: 2, branch: 1, capture: 2]
@Field static final Map HAM_DRIVER_WHY = [
waiting: 'waits or delays, which hold state between runs',
shared : 'shares variables or private booleans with other rules',
reaches: 'starts, stops or pauses other rules',
branch : 'branches, so there is more than one path through it',
capture: 'captures and restores device state',
]
Map hamComplexity(Map rule, Collection known = null) {
if (rule == null || rule.hasDecodedFlow != true) {
return [score: null, band: 'unknown', drivers: [],
reasons: ['There is no decoded flow for this rule, so its difficulty is not known.']]
}
Set cons = ((Collection) (rule.constructs ?: [])) as Set
int score = 0
List drivers = []
List reasons = []
HAM_HARD.each { String key, List tokens ->
if (tokens.any { cons.contains(it) }) {
score += (HAM_WEIGHT[key] as int)
drivers << key
reasons << ("This rule ${HAM_DRIVER_WHY[key]}.".toString())
}
}
int steps = (rule.stepCount ?: 0) as int
if (steps >= 20) {
score += 2
reasons << "It is ${steps} steps long.".toString()
} else if (steps >= 10) {
score += 1
}
if (known != null) {
Set have = known as Set
List unmapped = ((List) (rule.constructs ?: [])).findAll { !have.contains(it) }.sort()
if (!unmapped.isEmpty()) {
score += unmapped.size()
reasons << ("HAI has no mapping for ${unmapped.size()} of its constructs, so part of it cannot be rebuilt.".toString())
}
}
String band = drivers.size() >= 3 ? 'involved' : (drivers.isEmpty() ? 'simple' : 'moderate')
if (reasons.isEmpty()) reasons << 'Nothing in this rule holds state or branches; it is a direct rebuild.'
return [score: score, band: band, drivers: drivers, reasons: reasons]
}
Map hamNo(String code, String message, Map extra = [:]) {
Map m = [ok: false, code: code, message: message]
m.putAll(extra ?: [:])
return m
}
@Field static final String RM_EVAL_WALK = 'left-to-right-short-circuit'
@Field static final String RM_HAI_SCHEMA = 'hai.rule/1'
@Field static final String RM_HUB_VARIABLE_PREFIX = 'hv:'
@Field static final String RM_EVENT_DEVICE_KEY = 'eventDevice'
@Field static final Map RM_DAYS = [
monday: 'mon', tuesday: 'tue', wednesday: 'wed', thursday: 'thu',
friday: 'fri', saturday: 'sat', sunday: 'sun',
]
@Field static final Map RM_TRIG_VALUES = [
'HSM Status': ['armedAway', 'armingAway', 'armedHome', 'armingHome', 'armedNight', 'armingNight', 'disarmed', 'allDisarmed'],
'HSM Alert': ['intrusion', 'intrusion-delay', 'intrusion-home', 'intrusion-home-delay', 'intrusion-night',
'intrusion-night-delay', 'smoke', 'water', 'rule', 'arming', 'cancel'],
'Switch': ['on', 'off'], 'Contact': ['open', 'closed'], 'Motion': ['active', 'inactive'],
'Presence': ['present', 'not present'], 'Lock': ['locked', 'unlocked'], 'Water': ['wet', 'dry'],
'Smoke': ['clear', 'detected', 'tested'], 'Door': ['open', 'closed', 'opening', 'closing', 'unknown'],
'Garage door': ['open', 'closed', 'opening', 'closing', 'unknown'],
]
@Field static final Map RM_CAPABILITY_ATTR = [
'Contact': 'contact', 'Motion': 'motion', 'Door': 'door', 'Switch': 'switch', 'Lock': 'lock',
'Presence': 'presence', 'Water': 'water', 'Smoke': 'smoke', 'Illuminance': 'illuminance',
'Temperature': 'temperature', 'Humidity': 'humidity', 'Power': 'power', 'Battery': 'battery',
'Window Shade': 'windowShade', 'Dimmer': 'level', 'Fan Speed': 'speed',
'Thermostat mode': 'thermostatMode', 'Thermostat state': 'thermostatOperatingState',
'Thermostat heat setpoint': 'heatingSetpoint', 'Thermostat cool setpoint': 'coolingSetpoint',
'Thermostat fan mode': 'thermostatFanMode', 'Water sensor': 'water', 'Smoke detector': 'smoke',
'Carbon monoxide detector': 'carbonMonoxide', 'Carbon dioxide sensor': 'carbonDioxide',
'Acceleration': 'acceleration', 'Energy meter': 'energy', 'Power meter': 'power',
'Power source': 'powerSource', 'Tamper alert': 'tamper',
]
@Field static final Set RM_ACT_METHODS = ['getOnOffSwitch', 'getDelay', 'getSetPrivateBoolean',
'getMsg', 'getLogMsg', 'getDefinedAction',
'getCapture', 'getRestore', 'getSetColor', 'getSetVariable',
'getSetColorTemp', 'getSetVolume',
'getRuleActions', 'getStopActions', 'getPauseResumeRules',
'getSetDimmer', 'getAdjustDimmer', 'getFlashSwitch',
'getRefreshSwitch', 'getPollSwitch', 'getChime', 'getSetMode',
'getComment', 'getHTTPPost', 'getOCGarage',
'getToggleSwitch', 'getToggleDimmer', 'getStopDimmer',
'getShadePosition', 'getAdjustFan', 'getExitRule', 'getStopRepeat',
'getHTTPGet', 'getPingIP', 'getWriteLocalFile', 'getAppendLocalFile',
'getDeleteLocalFile',
'getRLDimmer', 'getRLShade', 'getStopShade', 'getLULock',
'getMuteUnmute', 'getFanSpeed', 'getPushButton', 'getFadeDimmer',
'getFadeCT', 'getToggleColor', 'getSetThermostat', 'getModeSwitch',
'getChooseSwitch', 'getDimmersPerMode', 'getColorPerMode',
'getDelayPerMode', 'getOCValve', 'getSetHSM',
'getPushButtonPerMode', 'getChooseButton', 'getToggleColorTemp',
'getCancelDelay', 'getColorTempPerMode', 'getSetMusicPlayer', 'getSiren',
'getStopFade', 'getStopCTFade', 'getDisable', 'getActivateScene', 'getActivateScenePerMode'] as Set
@Field static final Set RM_ASSEMBLED_METHODS = ['getWaitRule', 'getWaitEvents', 'getRepeat', 'getEndRepeat', 'getWhile', 'getUntil'] as Set
@Field static final Set RM_BRANCH_METHODS = ['getIfThen', 'getElseIf', 'getElse', 'getEndIf'] as Set
@Field static final Set RM_COND_SPECIAL = ['Between two times', 'Time of day', 'Between two dates',
'On a Day', 'Days of week', 'Days of Week', 'Mode', 'Variable', 'Private Boolean',
'Custom Attribute'] as Set
@Field static final Set RM_NO_BEHAVIOUR = ['option:logging', 'option:displayCurrentValues'] as Set
Set rmVocabulary() {
Set v = [] as Set
RM_ACT_METHODS.each { v << ('action:' + it).toString() }
RM_BRANCH_METHODS.each { v << ('action:' + it).toString() }
RM_ASSEMBLED_METHODS.each { v << ('action:' + it).toString() }
RM_COND_SPECIAL.each { v << ('condition:' + it).toString() }
RM_CAPABILITY_ATTR.keySet().each { v << ('condition:' + it).toString() }
rmTrigAttr().keySet().each { v << ('trigger:' + it).toString() }
RM_TRIG_OTHER.each { v << ('trigger:' + it).toString() }
v << 'trigger:Certain Time (and optional date)'
v << 'trigger:Certain Time'
LOCATION_EVENTS.each { v << ('trigger:Location Event:' + it).toString() }
v << 'structure:actionDelay'
v << 'structure:conditionalTrigger'
v.addAll(RM_NO_BEHAVIOUR)
return v
}
Map rmDecodeTooOld(Map detail) {
Integer schema = detail?.schema as Integer
if (schema == null || schema >= 3) return null
return rmNo('RM_DECODE_TOO_OLD',
("Automation Map's decode is contract ${schema}, which does not say whether a trigger only fires " +
'while a condition holds. Update Automation Map to 2.4.9 or later and rescan before copying a rule.').toString())
}
Map rmRebuild(Map detailRule, List allRules = null, Map hubVariableTypes = null, Collection upgrades = null,
Map localVariables = null, Collection hubAddresses = null) {
Map unread = rmUnreadable(detailRule)
if (unread != null) return unread
Map t = rmTriggers(detailRule, allRules)
if (t.ok != true) return t
Map c = rmConditions(detailRule)
if (c.ok != true) return c
Map a = rmActions(detailRule, allRules, hubAddresses)
if (a.ok != true) return a
String rmId = rmBareId(detailRule.id)
Map doc = [schema : RM_HAI_SCHEMA,
id : ('rm:' + rmId).toString(),
name : rmRebuiltName(detailRule.name as String),
triggers: t.triggers,
actions : a.steps]
if (c.required != null) doc.requiredExpression = c.required
Map loc = rmLocaliseVariables(doc, hubVariableTypes, localVariables)
if (loc.ok != true) return loc
doc.refs = rmRefsFor(doc, detailRule, hubVariableTypes, loc.locals)
((Map) doc.refs).each { Object k, Object v ->
Map ref = v
if (ref?.kind != 'rmRule') return
Map hit = (allRules ?: []).find { Object o -> o instanceof Map && (((Map) o).id as String) in [ref.id as String, 'a' + ref.id] }
if (hit?.name) ref.name = ((hit.name as String).replaceAll(/\s*\((Rule-[\d.]+|child of Rule Machine)\)\s*$/, '')).toString()
}
rmTypeVariableValues(doc)
List behaviour = rmFaithful(doc, upgrades)
((upgrades ?: []) as List).collect { it as String }.findAll { it.startsWith('rename:') && it.contains('>') }.each { String u ->
String from = u.substring(7, u.indexOf('>'))
String to = u.substring(u.indexOf('>') + 1)
rmRenameCommand(doc.actions, from, to)
}
if (allRules != null && !allRules.isEmpty()) {
Set live = (allRules.collect { rmBareId(((Map) it).id) } as Set)
List dead = ((Map) doc.refs).keySet().findAll { String k ->
k.startsWith('rm:') && !live.contains(k.substring(3))
}.collect { ((String) it).substring(3) }.sort()
if (!dead.isEmpty()) {
return rmNo('RM_RULE_TARGET_GONE',
("This rule commands ${dead.size() == 1 ? 'a rule' : 'rules'} that no longer " +
"exist${dead.size() == 1 ? 's' : ''} on this hub (${dead.join(', ')}). Rule " +
'Machine keeps the reference after a rule is deleted and quietly does nothing ' +
'for it. HAI will not rebuild a rule around a step that cannot work - remove it ' +
'in Rule Machine first.').toString())
}
}
rmSafeRefKeys(doc)
Map out = [ok: true, doc: doc, skipped: a.skipped, invoked: t.invoked == true, rmId: rmId, behaviour: behaviour]
if (doc.hubPower != null) {
out.hubPower = doc.remove('hubPower')
out.hubPowerChosen = ((upgrades ?: []) as List).collect { it as String }.contains('hubPower')
}
return out
}
void rmSafeRefKeys(Map doc) {
Map refs = (doc.refs ?: [:])
Map rename = [:]
refs.keySet().each { Object k ->
String key = k as String
if (!(key ==~ /[A-Za-z][A-Za-z0-9_]*/)) {
String safe = key.replaceAll(/[^A-Za-z0-9_]/, '_')
if (!(safe ==~ /[A-Za-z].*/)) safe = 'r_' + safe
rename[key] = safe
}
}
if (rename.isEmpty()) return
Map out = [:]
refs.each { k, v -> out[(rename[k as String] ?: k) as String] = v }
Closure walk
walk = { Object node ->
if (node instanceof Map) {
Map m = node
m.keySet().toList().each { Object f ->
Object v = m[f]
if (v instanceof String && rename.containsKey(v)) m[f] = rename[v]
else if (v instanceof List) m[f] = ((List) v).collect { Object r -> (r instanceof String && rename.containsKey(r)) ? rename[r] : r }
walk(m[f])
}
} else if (node instanceof List) {
((List) node).each { walk(it) }
}
}
doc.remove('refs')
walk(doc)
doc.refs = out
}
void rmRenameCommand(Object v, String from, String to) {
if (v instanceof List) { ((List) v).each { rmRenameCommand(it, from, to) }; return }
if (!(v instanceof Map)) return
Map m = v
if (m.type == 'command' && m.command == from) m.command = to
m.values().each { Object x -> if (x instanceof List || x instanceof Map) rmRenameCommand(x, from, to) }
}
@Field static final String RM_LOCK_CODE_ATTR = 'lastCodeName'
@Field static final Set RM_UPGRADES = ['restart', 'changeOnly', 'stopOnUnknown', 'hubPower'] as Set
List rmFaithful(Map doc, Collection upgrades = null) {
Set chosen = ((upgrades ?: []) as List).collect { it as String }.findAll { RM_UPGRADES.contains(it) } as Set
List lines = []
boolean delays = false
boolean waits = false
boolean anyIf = false
rmEachStep((List) doc.actions) { Map st ->
if (st.type == 'wait' && st.waitKind == 'delay') delays = true
if (st.type == 'wait' && st.waitKind in ['forEvents', 'until']) waits = true
if (st.type == 'if') anyIf = true
}
List power = []
boolean viaWeb = false
rmEachStep((List) doc.actions) { Map st ->
if (st.type == 'hubShutdown') power << 'shutdown'
else if (st.type == 'hubReboot') power << 'reboot'
else if (st.type == 'http' && schemaHubMaintenance(st.url)) { power << (st.url as String); viaWeb = true }
}
if (!power.isEmpty()) {
boolean ok = chosen.contains('hubPower')
String low = power.join(' ').toLowerCase()
String does = low.contains('shutdown') ? 'shuts down' : (low.contains('reboot') || low.contains('restart')) ? 'reboots'
: 'runs a maintenance page on'
String sends = viaWeb ? " (it sends ${power.find { (it as String).contains('/') }})".toString() : ''
doc.hubPower = power
lines << [key: 'hubPower', differs: false, warn: !ok,
text: ok
? "You chose to copy it: like the Rule Machine rule, this copy ${does} your hub${sends}.".toString()
: ("Warning: this rule ${does} your hub${sends}. Tick \"Copy it anyway\" below " +
'if you want the HAI copy to do the same; without the tick, Copy leaves this rule alone.').toString(),
upgrade: [key: 'hubPower', chosen: ok,
label: "Copy it anyway, including the step that ${does} the hub".toString(),
tip: "The HAI copy ${does} your hub whenever the rule reaches that step, exactly as " +
'the Rule Machine rule does, while "Allow rules to reboot or shut down the hub" is on in HAI ' +
'Engine. A restart or shutdown stops everything on the hub, so only tick this if that is what you want.']]
}
if (delays && !waits) {
if (chosen.contains('restart')) {
doc.rerunPolicy = 'restart'
} else {
doc.rerunPolicy = 'parallel'
doc.parallelLimit = LIMIT_PARALLEL_RUNS
}
lines << [key: 'rerun', differs: chosen.contains('restart'),
text: chosen.contains('restart')
? 'Upgraded: a new trigger restarts the rule, so only the latest one counts. Rule Machine would run it again for each trigger.'
: ("As in Rule Machine, each trigger runs the rule again, its delays included, up to ${LIMIT_PARALLEL_RUNS} runs at once.").toString(),
upgrade: [key: 'restart', chosen: chosen.contains('restart'),
label: 'Restart on a new trigger, so only the latest one counts',
tip: 'Rule Machine starts the rule again on every trigger, so a sensor that triggers three times ' +
'during a delay runs the rest of the rule three times. With this upgrade a new trigger ' +
'cancels the run in progress and starts again, so the rule finishes once, from the latest ' +
'trigger. Usually what a motion or door rule means. Leave it off if each trigger must count.']]
} else if (waits) {
doc.rerunPolicy = 'restart'
lines << (delays
? [key: 'rerun', differs: true,
text: 'Differs from Rule Machine on a re-trigger: Rule Machine cancels a wait in progress but lets a delay finish; this copy cancels both and starts again.']
: [key: 'rerun', differs: false,
text: 'As in Rule Machine, a new trigger cancels a wait in progress and starts again.'])
}
List devTrigs = ((List) (doc.triggers ?: [])).findAll { ((Map) it).kind == 'deviceAttribute' }
if (!devTrigs.isEmpty()) {
boolean onChange = chosen.contains('changeOnly')
devTrigs.each { Object tr -> if (onChange) ((Map) tr).remove('discipline') else ((Map) tr).discipline = 'event' }
String what = devTrigs.size() == 1 ? 'its device trigger' : "its ${devTrigs.size()} device triggers"
lines << [key: 'reports', differs: onChange,
text: onChange
? "Upgraded: ${what} start the rule only when a reading changes, not when a device repeats it. Rule Machine starts on every report.".toString()
: "As in Rule Machine, ${what} start the rule on every report, including a device repeating the same reading.".toString(),
upgrade: [key: 'changeOnly', chosen: onChange,
label: 'Only on a real change, ignoring a device that repeats itself',
tip: 'Some devices report the same reading again: a motion sensor saying active while it is ' +
'already active, a thermometer every minute. Rule Machine starts the rule each time. With ' +
'this upgrade it starts only when the reading changes. Leave it off if the repeats matter, ' +
'for example a motion sensor that keeps a light on by re-reporting active.']]
}
if (anyIf) {
boolean stop = chosen.contains('stopOnUnknown')
doc.ifUnknown = stop ? 'stop' : 'otherwise'
if (stop) rmEachStep((List) doc.actions) { Map st ->
if (st.type != 'if') return
rmKnownOnly(st.condition)
((List) (st.elseIf ?: [])).each { Object b -> if (b instanceof Map) rmKnownOnly(((Map) b).condition) }
}
lines << [key: 'unknown', differs: stop,
text: stop
? 'Upgraded: if a reading in an IF cannot be read, this copy stops the run and records why. Rule Machine would treat it as not met and run the ELSE.'
: 'As in Rule Machine, if a reading in an IF cannot be read, its comparison counts as false: NOT of it is true, and otherwise the next ELSE-IF or the ELSE runs.',
upgrade: [key: 'stopOnUnknown', chosen: stop,
label: 'Stop instead of running the ELSE when a reading is missing',
tip: 'When a device in an IF cannot be read (offline, or never reported), Rule Machine treats ' +
'the condition as not met and runs the ELSE. That is right when the ELSE is a safety ' +
'catch, such as turning a heater off. It is wrong when the ELSE claims something is true, ' +
'such as announcing all clear, because nobody knows. With this upgrade the run stops ' +
'there instead and records why. Leave it off if the ELSE is a safety catch.']]
}
return lines
}
void rmKnownOnly(Object node) {
if (!(node instanceof Map)) return
Map n = node
n.remove('unknownAs')
if (n.of instanceof List) ((List) n.of).each { rmKnownOnly(it) } else rmKnownOnly(n.of)
}
void rmEachStep(List steps, Closure visit) {
(steps ?: []).each { Object o ->
if (!(o instanceof Map)) return
Map st = o
visit(st)
st.each { Object k, Object v ->
if (!(v instanceof List)) return
((List) v).each { Object x ->
if (!(x instanceof Map)) return
if (((Map) x).containsKey('type')) rmEachStep([x], visit)
else ((Map) x).values().findAll { it instanceof List }.each { rmEachStep((List) it, visit) }
}
}
}
}
String rmRebuiltName(String rmName) {
String base = (rmName ?: 'Rule').replaceAll(/\s*\((?:Rule-[\d.]+|child of Rule Machine|runs on a schedule[^)]*|could not be read)\)\s*$/, '').trim()
if (base.isEmpty()) base = 'Rule'
return (base + ' (from Rule Machine)').take(80)
}
Map rmRefsFor(Map doc, Map detailRule, Map hubVariableTypes = null, Map locals = null) {
Set keys = [] as Set
rmCollectRefs(doc, keys)
Set named = [] as Set
rmTextVariables(doc.actions, named)
named.each { Object n ->
String local = (RULE_VARIABLE_PREFIX + n).toString()
keys << (keys.contains(local) || locals?.containsKey(local) ? local : (RM_HUB_VARIABLE_PREFIX + n).toString())
}
Map needs = rmCapabilitiesNeeded(doc)
Map types = rmVariableTypes(doc)
Map names = rmDevicesNamed(detailRule)
Map out = [:]
keys.sort().each { Object ko ->
String k = ko as String
if (k.startsWith('dev:')) {
String bare = k.substring(4)
String name = (names[bare] ?: names[k]) as String
Map entry = [kind: 'device', id: k, name: name ?: k]
Set caps = (Set) (needs[k] ?: ([] as Set))
if (!caps.isEmpty()) entry.capabilities = caps.sort()
out.put(k, entry)
} else if (k.startsWith(RM_HUB_VARIABLE_PREFIX)) {
Map e = [kind: 'variable', id: k, name: k.substring(RM_HUB_VARIABLE_PREFIX.length())]
String hubType = hubVariableTypes?.get(e.name) as String
e.type = (hubType != null ? HUB_VARIABLE_TYPES.get(hubType.toLowerCase()) : null) ?: (types[k] ?: 'string')
out.put(k, e)
} else if (k.startsWith('rm:')) {
out.put(k, [kind: 'rmRule', id: k.substring(3), name: k])
} else if (k == 'self') {
out.put(k, [kind: 'self'])
} else if (k == RM_EVENT_DEVICE_KEY) {
out.put(k, [kind: 'eventDevice'])
} else if (k == PRIVATE_BOOLEAN_ID) {
out.put(k, [kind: 'variable', id: k, name: k.substring(3), scope: 'rule', type: 'boolean', initial: true])
} else if (k.startsWith(RULE_VARIABLE_PREFIX)) {
Map lv = locals?.get(k)
Map e = [kind: 'variable', id: k, name: k.substring(RULE_VARIABLE_PREFIX.length()), scope: 'rule',
type: (lv?.type ?: types[k] ?: 'string')]
if (lv != null && lv.containsKey('initial')) e.initial = lv.initial
out.put(k, e)
}
}
return out
}
@Field static final Map RM_LOCAL_VARIABLE_TYPES = [integer: 'number', bigdecimal: 'number', decimal: 'number', number: 'number',
boolean: 'boolean', string: 'string', datetime: 'datetime',
date: 'date', time: 'time']
Map rmLocaliseVariables(Map doc, Map hubVariableTypes, Map localVariables) {
boolean hubKnown = hubVariableTypes != null && !hubVariableTypes.isEmpty()
if (localVariables == null && !hubKnown) return [ok: true, locals: [:]]
Set used = [] as Set
Closure isTriggerVariable = { Map m -> m.kind == 'hubVariable' }
Closure collect
collect = { Object node ->
if (node instanceof List) { ((List) node).each { collect(it) }; return }
if (!(node instanceof Map)) return
Map m = node
m.each { Object k, Object v ->
if (k == 'ref' && v instanceof String && ((String) v).startsWith(RM_HUB_VARIABLE_PREFIX)) {
if (!isTriggerVariable(m)) used << ((String) v).substring(RM_HUB_VARIABLE_PREFIX.length())
} else collect(v)
}
}
collect(doc)
Map locals = [:]
for (Object o : used.sort()) {
String name = o as String
boolean inHub = hubKnown && hubVariableTypes.containsKey(name)
boolean local
if (localVariables != null) {
local = localVariables.containsKey(name)
if (local && inHub) {
return rmNo('RM_LOCAL_VARIABLE',
("Rule Machine local variable ${name} has the same name as a hub variable, and Rule Machine " +
"stores both by name, so HAI cannot tell which one this rule means. Rename one of them in " +
'Rule Machine and copy the rule again.').toString())
}
} else local = !inHub
if (!local) continue
String id = (RULE_VARIABLE_PREFIX + name).toString()
if (id == PRIVATE_BOOLEAN_ID) {
return rmNo('RM_LOCAL_VARIABLE',
("Rule Machine local variable ${name} has the name HAI gives every rule's private boolean, so " +
'the copy would mix the two up. Rename it in Rule Machine and copy the rule again.').toString())
}
Map lv = [:]
Object meta = localVariables?.get(name)
if (meta instanceof Map) {
String rmType = ((((Map) meta).type ?: '') as String).toLowerCase()
String type = RM_LOCAL_VARIABLE_TYPES.get(rmType) as String
if (type != null) {
lv.type = type
Object initial = rmLocalInitial(type, ((Map) meta).value)
if (initial != null) lv.initial = initial
}
}
locals.put(id, lv)
}
if (locals.isEmpty()) return [ok: true, locals: locals]
Closure rename
rename = { Object node ->
if (node instanceof List) { ((List) node).each { rename(it) }; return }
if (!(node instanceof Map)) return
Map m = node
Object r = m.ref
if (r instanceof String && ((String) r).startsWith(RM_HUB_VARIABLE_PREFIX) && !isTriggerVariable(m)) {
String id = (RULE_VARIABLE_PREFIX + ((String) r).substring(RM_HUB_VARIABLE_PREFIX.length())).toString()
if (locals.containsKey(id)) m.ref = id
}
m.values().each { rename(it) }
}
rename(doc)
return [ok: true, locals: locals]
}
Map rmLocalVariablesFrom(Object status) {
Object rows = status instanceof Map ? ((Map) status).appState : null
if (!(rows instanceof List)) return null
Map row = ((List) rows).find { it instanceof Map && ((Map) it).name == 'allLocalVars' }
Object v = row?.value
if (v instanceof String) {
try { v = new groovy.json.JsonSlurper().parseText((String) v) } catch (Exception e) { return null }
}
if (v == null) return [:]
return v instanceof Map ? v : null
}
Object rmLocalInitial(String type, Object v) {
if (v == null) return null
switch (type) {
case 'number':
if (v instanceof Number) return v
String t = (v as String).trim()
if (!(t ==~ /-?\d+(\.\d+)?/)) return null
return t.contains('.') ? new BigDecimal(t) : (t as Long)
case 'boolean':
if (v instanceof Boolean) return v
return (v as String) in ['true', 'false'] ? ((v as String) == 'true') : null
default:
return (v instanceof String || v instanceof Number) ? v.toString() : null
}
}
void rmTypeVariableValues(Map doc) {
Map refs = (doc.refs ?: [:])
Closure walk
walk = { Object node ->
if (node instanceof Map) {
Map n = node
if (n.type == 'variable' && n.ref instanceof String && n.value instanceof String) {
String t = ((Map) refs.get(n.ref))?.type as String
String v = ((String) n.value).trim()
if (t == 'boolean' && v in ['true', 'false']) n.value = (v == 'true')
else if (t == 'number' && v ==~ /-?\d+(\.\d+)?/) n.value = (v.contains('.') ? new BigDecimal(v) : (v as Long))
}
n.values().each { walk(it) }
return
}
if (node instanceof List) ((List) node).each { walk(it) }
}
walk(doc.triggers)
walk(doc.requiredExpression)
walk(doc.actions)
}
Map rmCapabilitiesNeeded(Map doc) {
Map needs = [:]
((List) (doc.triggers ?: [])).each { Object to ->
Map t = to
if (t.kind != 'button' || !(t.ref instanceof String)) return
String cap = BUTTON_CAPABILITY.get((t.action ?: 'pushed') as String) as String
if (cap == null) return
Set set = (Set) needs.get(t.ref)
if (set == null) { set = [] as Set; needs.put(t.ref, set) }
set << cap
}
rmWalkSteps((List) (doc.actions ?: [])) { Map a ->
if (a.type != 'command' || !(a.command instanceof String)) return
Map op = schemaOperation(a.command as String)
if (op == null) return
List refs = ((a.ref != null ? [a.ref] : []) + (a.refs instanceof List ? a.refs : []))
refs.each { Object key ->
Set set = (Set) needs.get(key)
if (set == null) { set = [] as Set; needs.put(key, set) }
set.addAll((List) (op.requires ?: []))
}
}
return needs
}
void rmWalkSteps(List steps, Closure each) {
(steps ?: []).each { Object o ->
if (!(o instanceof Map)) return
Map a = o
each(a)
if (a.then instanceof List) rmWalkSteps((List) a.then, each)
if (a.otherwise instanceof List) rmWalkSteps((List) a.otherwise, each)
if (a.elseIf instanceof List) {
((List) a.elseIf).each { Object b ->
if (b instanceof Map && ((Map) b).then instanceof List) rmWalkSteps((List) ((Map) b).then, each)
}
}
}
}
Map rmVariableTypes(Map doc) {
Map out = [:]
Closure look
look = { Object node ->
if (node instanceof Map) {
Map n = node
if (n.type == 'variable' && n.ref instanceof String && n.containsKey('value') && !(n.value instanceof Map)) {
Object v = n.value
String t = v instanceof Boolean ? 'boolean' : (v instanceof Number ? 'number' : 'string')
out.put(n.ref, t)
}
if (n.type == 'setVariable' && n.ref instanceof String && !out.containsKey(n.ref)) {
String t = n.containsKey('value')
? (n.value instanceof Boolean ? 'boolean' : (n.value instanceof Number ? 'number' : 'string'))
: (n.op in ['add', 'math'] ? 'number' : null)
if (t != null) out.put(n.ref, t)
}
n.each { Object k, Object v -> look(v) }
return
}
if (node instanceof List) ((List) node).each { look(it) }
}
look(doc)
return out
}
void rmTextVariables(Object node, Set out) {
if (node instanceof Map) { ((Map) node).each { k, v -> if (k != 'refs') rmTextVariables(v, out) }; return }
if (node instanceof List) { ((List) node).each { rmTextVariables(it, out) }; return }
if (!(node instanceof String) || !((String) node).contains('%')) return
java.util.regex.Matcher m = ((String) node) =~ /%([^%\s][^%]{0,63})%/
while (m.find()) {
String n = m.group(1).trim()
if (n && !(n in ['device', 'value', 'date', 'time', 'now', 'text', 'elapsed']) && !(n ==~ /^(date|time|now):.*/)) out << n
}
}
void rmCollectRefs(Object node, Set out) {
if (node instanceof Map) {
((Map) node).each { Object k, Object v ->
if ((k == 'refs' || k == 'rules') && v instanceof List) {
((List) v).each { if (it instanceof String) out << it }
} else if (k == 'ref' && v instanceof String) {
out << v
} else if (k != 'refs' && k != 'rules') {
rmCollectRefs(v, out)
}
}
return
}
if (node instanceof List) ((List) node).each { rmCollectRefs(it, out) }
}
Map rmTrigAttr() {
return RM_CAPABILITY_ATTR + ['Garage door': 'door', 'Valve': 'valve', 'Music player': 'status',
'Security keypad': 'securityKeypad',
'Physical Switch': 'switch', 'Digital Switch': 'switch',
'Physical Lock': 'lock', 'Physical dimmer level': 'level']
}
@Field static final Map RM_TRIG_EVENT_TYPE = ['Physical Switch': 'physical', 'Digital Switch': 'digital',
'Physical Lock': 'physical', 'Physical dimmer level': 'physical']
@Field static final Set RM_TRIG_OTHER = ['Button', 'Mode', 'Variable', 'Periodic Schedule',
'Location Event', 'Custom Attribute', 'HSM Status', 'HSM Alert',
'Local End Point', 'Cloud End Point', 'Rule paused'] as Set
@Field static final Map RM_TRIG_THRESHOLD = ['>': 'above', '<': 'below', '>=': 'atLeast', '<=': 'atMost',
'\u2265': 'atLeast', '\u2264': 'atMost']
Map rmTriggers(Map detailRule, List allRules = null) {
Map unread = rmUnreadable(detailRule)
if (unread != null) return unread
if (detailRule == null) return rmNo('RM_RULE_MISSING', 'Automation Map holds no detail for this rule.')
List trigs = (detailRule.triggers instanceof List) ? detailRule.triggers : []
if (trigs.isEmpty()) {
return [ok: true, triggers: [[kind: 'ruleInvocation']], count: 0, invoked: true,
calledByRule: rmIsCalledByAnother(detailRule, allRules)]
return rmNo('RM_TRIG_NONE',
((allRules == null
? 'Automation Map holds no triggers for this rule, and HAI was not given the other rules to check whether one of them runs it. '
: 'Automation Map holds no triggers for this rule and no other rule runs it. ') +
'A rule that nothing starts looks complete and never fires.').toString())
}
List out = []
for (Object o : trigs) {
Map r = rmTrigger((Map) o)
if (r.ok != true) return r
Map gate = rmTriggerCondition((Map) o, detailRule)
if (gate != null && gate.ok != true) return gate
List made = r.triggers
if (gate != null) made = made.collect { Object tr ->
Map t = tr
t + [condition: t.condition != null ? [type: 'all', of: [t.condition, gate.node]] : gate.node]
}
out.addAll(made)
}
if (out.isEmpty()) {
return [ok: true, triggers: [[kind: 'ruleInvocation']], count: 0, invoked: true,
calledByRule: rmIsCalledByAnother(detailRule, allRules)]
}
return [ok: true, triggers: out, count: trigs.size()]
}
Map rmTriggerCondition(Map trig, Map detailRule) {
Map ops = (trig.operands ?: [:])
if (ops.conditionMissing == true) {
return rmNo('RM_TRIG_CONDITION_MISSING',
'This trigger is marked conditional in Rule Machine, and Automation Map found no condition for it.',
trig.index)
}
if (ops.condition == null) return null
String idx = ops.condition.toString()
List conds = (detailRule.conditions instanceof List) ? detailRule.conditions : []
Map c = conds.find { Object x -> (((Map) x).index as Object)?.toString() == idx }
if (c == null) {
return rmNo('RM_TRIG_CONDITION_GONE',
"This trigger only fires while condition ${idx} holds, and the rule has no condition ${idx}.".toString(),
trig.index)
}
if ((c.capability as String) == 'Mode' && ((List) (((Map) (c.operands ?: [:])).modes ?: [])).isEmpty() &&
((List) (((Map) (c.operands ?: [:])).ids ?: [])).isEmpty()) {
return null
}
Map t = rmCondition(c)
if (t.ok != true) return t
return [ok: true, node: t.node]
}
Map rmUnreadable(Map detailRule) {
if (detailRule == null) return null
String status = detailRule.status as String
if (status == 'unreadable') {
return rmNo('RM_RULE_UNREADABLE',
('Automation Map could not fully read this rule, so part of it is missing and it does ' +
'not say which part. On this hub that is the trigger, and a rule rebuilt without one ' +
'runs at the wrong times or not at all.'))
}
Map partial = rmDecodeFailed(detailRule)
if (partial != null) return partial
if (detailRule.hasDecodedFlow == false) {
boolean empty = ((List) (detailRule.conditions ?: [])).isEmpty() &&
((List) (detailRule.actions ?: [])).isEmpty() &&
((Map) (detailRule.decodeFailures ?: [:])).isEmpty()
if (empty) {
return rmNo('RM_RULE_EMPTY',
('Nothing to copy: this rule has no actions in Rule Machine, so a copy would do nothing (it looks like a draft). ' +
'Finish it in Rule Machine and scan again, or delete it there if it is not needed.'))
}
return rmNo('RM_RULE_UNDECODED',
'Automation Map read this rule but could not work out what it does, so there is nothing to rebuild from.')
}
return null
}
@Field static final Map RM_DECODE_SECTIONS = [triggers: 'triggers', conditions: 'conditions',
expressions: 'condition logic (the IF and Required Expressions)',
actions: 'actions']
Map rmDecodeFailed(Map detailRule) {
Map fails = (detailRule?.decodeFailures instanceof Map) ? detailRule.decodeFailures : [:]
List failed = fails.findAll { Object k, Object v -> v != null && v != false && (v as String) != '' }
.keySet().collect { it as String }
if (failed.isEmpty()) return null
List ordered = RM_DECODE_SECTIONS.keySet().toList().findAll { failed.contains(it) } +
failed.findAll { !RM_DECODE_SECTIONS.containsKey(it) }.sort()
List words = ordered.collect { (RM_DECODE_SECTIONS[it] ?: it) as String }
String named = words.size() == 1 ? words[0] : (words[0..-2].join(', ') + ' and ' + words[-1])
return rmNo('RM_RULE_PARTIAL',
("Automation Map could not read this rule's ${named}, so that part is missing from its copy of the rule. " +
'A copy rebuilt without it would run at the wrong times or do the wrong thing, so HAI will not make one. ' +
'Scan again in Automation Map; if it still fails, the decoder needs fixing for this rule.').toString())
}
boolean rmIsCalledByAnother(Map detailRule, List allRules) {
if (allRules == null) return false
String me = rmBareId(detailRule.id)
if (me == null) return false
for (Object o : allRules) {
Map other = o
String them = rmBareId(other.id)
if (them == me) continue
for (Object so : ((List) (other.steps ?: []))) {
for (Object t : ((List) (((Map) so).ruleTargets ?: []))) {
if ((t as String) == me) return true
}
}
}
return false
}
String rmBareId(Object id) {
String s = (id as Object)?.toString()
return s == null ? null : (s.startsWith('a') ? s.substring(1) : s)
}
Map rmTrigger(Map trig) {
if (trig == null) return rmNo('RM_TRIG_MISSING', 'There is no trigger here to translate.')
String cap = trig.capability as String
Map ops = (trig.operands ?: [:])
boolean allOf = ops.allDevices == true
if (cap == 'Mode') {
List modes = (ops.modes instanceof List) ? ops.modes : []
if (modes.isEmpty()) return rmNo('RM_TRIG_MODE', 'This mode trigger names no mode.', trig.index)
return [ok: true, triggers: [[kind: 'mode', to: modes.collect { it as String }]]]
}
if (cap == 'HSM Status') {
String st = ops.value as String
if (!((List) RM_TRIG_VALUES['HSM Status']).contains(st)) {
return rmNo('RM_TRIG_VALUE_IMPOSSIBLE', "HAI has no HSM status '${st}'.".toString(), trig.index)
}
return [ok: true, triggers: [[kind: 'hsmStatus', to: [st]]]]
}
if (cap == 'HSM Alert') {
String al = ops.value as String
if (!((List) RM_TRIG_VALUES['HSM Alert']).contains(al)) {
return rmNo('RM_TRIG_VALUE_IMPOSSIBLE', "HAI has no HSM alert '${al}'.".toString(), trig.index)
}
return [ok: true, triggers: [[kind: 'hsmAlert', alerts: [al]]]]
}
if (cap == 'Local End Point' || cap == 'Cloud End Point') {
return [ok: true, triggers: [[kind: 'endpoint']]]
}
if (cap == 'Location Event') {
String ev = ops.value as String
if (!LOCATION_EVENTS.contains(ev)) {
return rmNo('RM_TRIG_LOCATION_EVENT',
"HAI has no location event called '${ev}'.".toString(), trig.index)
}
return [ok: true, triggers: [[kind: 'locationEvent', events: [ev]]]]
}
if (cap == 'Variable') {
String name = ops.name as String
if (name == null || name.trim().isEmpty()) {
return rmNo('RM_TRIG_VARIABLE', 'This variable trigger does not say which variable.', trig.index)
}
String comp = ops.comparator as String
if (comp != null && comp != '*changed*') {
String what = ops.value == null ? 'a value' : "'${ops.value}'".toString()
Map op = rmComparator(comp)
Map val = op.ok == true ? rmValue(ops.value) : null
if (op.ok != true || val?.ok != true) {
return rmNo('RM_TRIG_VARIABLE_COMPARE',
("This trigger fires on every change of ${name} while ${name} ${comp} ${what} holds " +
'(measured: not only when it crosses), and HAI does not recognise that comparison or ' +
'value. To build it in HAI, use a trigger on any change of the variable plus a ' +
'condition on it; otherwise keep the rule in Rule Machine.').toString(), trig.index)
}
String vref = (HUB_VARIABLE_PREFIX + name).toString()
return [ok: true, triggers: [[kind: 'hubVariable', ref: vref,
condition: [type: 'variable', ref: vref, op: op.op,
value: rmComparedValue(op.op as String, val.value)]]]]
}
return [ok: true, triggers: [[kind: 'hubVariable', ref: (HUB_VARIABLE_PREFIX + name).toString()]]]
}
if (cap == 'Periodic Schedule') {
return rmTrigPeriodic(ops, trig.index)
}
if (cap != null && cap.startsWith('Certain Time')) {
return rmTrigAtTime(ops, trig.index)
}
if (cap == 'Rule paused') {
return rmTrigRulePaused(ops, trig.index)
}
if (cap == 'Private Boolean') {
return rmNo('RM_TRIG_UNMAPPED',
('This rule starts when its Private Boolean changes. HAI keeps the Private Boolean and can test ' +
'it in a condition, but has no trigger that fires when it changes, so the rule is not copied. ' +
'Keep the rule in Rule Machine, or start it in HAI from whatever sets the Private Boolean.').toString(),
trig.index)
}
if (cap == 'Days of Week Schedule') {
return rmNo('RM_TRIG_UNMAPPED',
('This is a Days of Week Schedule trigger. How Rule Machine stores its times and days has not been ' +
'measured, so HAI does not guess them and the rule is not copied. HAI can build the same schedule: ' +
'a time trigger limited to the days you choose.').toString(), trig.index)
}
List devs = (ops.devices instanceof List) ? ops.devices : []
if (devs.isEmpty()) {
return rmNo('RM_TRIG_DEVICE', "This ${cap} trigger names no devices.".toString(), trig.index)
}
List refs = []
for (Object o : devs) {
String id = o instanceof Map ? (((Map) o).id as String) : (o as String)
if (id == null || !(id ==~ /(dev:)?\d+/)) {
return rmNo('RM_TRIG_DEVICE_ID',
("This ${cap} trigger identifies a device as " +
"'${o instanceof Map ? ((Map) o).name : o}' rather than by id.").toString(),
trig.index)
}
refs << (id.startsWith('dev:') ? id : 'dev:' + id)
}
if (cap == 'Button') {
Integer number = ops.button == null ? null : (ops.button as Integer)
if (number == null) return rmNo('RM_TRIG_BUTTON', 'This button trigger has no button number.', trig.index)
String action = ops.value as String
if (!BUTTON_ACTIONS.contains(action)) {
return rmNo('RM_TRIG_BUTTON_ACTION',
"HAI does not know the button action '${action}'.".toString(), trig.index)
}
return [ok: true, triggers: refs.collect { [kind: 'button', ref: it, number: number, action: action] }]
}
if (cap == 'Lock codes') {
String code = "${ops.value ?: ''}".trim()
if (!code || code.equalsIgnoreCase('unlocked')) return [ok: true, triggers: [], unfinished: true]
return [ok: true, triggers: refs.collect { [kind: 'deviceAttribute', ref: it, attribute: RM_LOCK_CODE_ATTR,
op: 'is', value: code] }]
}
String attr = cap == 'Custom Attribute' ? (ops.attribute as String) : (rmTrigAttr()[cap] as String)
if (attr == null) {
return rmNo('RM_TRIG_UNMAPPED',
("HAI has no mapping for the trigger '${cap}': what Rule Machine listens to for it has not " +
'been measured, so the rule is not copied. Keep the rule in Rule Machine, or build the ' +
'trigger in HAI on the device attribute you mean.').toString(), trig.index)
}
String comp = ops.comparator as String
boolean changed = comp == '*changed*' || (comp == null && ops.value == '*changed*')
if (!changed && ops.value != null && RM_TRIG_VALUES.containsKey(cap) && (comp == null || comp == '=' || comp == 'is')) {
List allowed = RM_TRIG_VALUES[cap]
if (!allowed.contains(ops.value as String)) {
return rmNo('RM_TRIG_VALUE_IMPOSSIBLE',
("This ${cap} trigger waits for '${ops.value}', which a ${cap.toLowerCase()} never " +
"reports (it reports ${allowed.join(' or ')}), so it could never fire. It is " +
'left for a person rather than copied.').toString(), trig.index)
}
}
List built = []
if (changed) {
built = refs.collect { [kind: 'deviceAttribute', ref: it, attribute: attr] }
} else if (comp != null && RM_TRIG_THRESHOLD.containsKey(comp)) {
Object val = rmTrigNumber(ops.value)
if (val == null) {
return rmNo('RM_TRIG_THRESHOLD_VALUE',
("This trigger compares the reading with '${ops.value}', which is not a number.").toString(), trig.index)
}
built = refs.collect { [kind: 'deviceAttribute', ref: it, attribute: attr,
op: RM_TRIG_THRESHOLD[comp], value: val] }
} else {
if (comp != null && comp != '=' && comp != 'is') {
Map c = rmComparator(comp)
if (c.ok != true) return c
}
Object val = ops.value
if (val == null) return rmNo('RM_TRIG_VALUE', "This ${cap} trigger has no value.".toString(), trig.index)
Object num = rmTrigNumber(val)
built = refs.collect { [kind: 'deviceAttribute', ref: it, attribute: attr, op: 'is',
value: num != null ? num : val] }
}
if (allOf && refs.size() > 1) {
Map every = [type: 'deviceAttribute', refs: refs, match: 'all', attribute: attr]
Map first = built[0]
if (first.op != null) { every.op = first.op; every.value = first.value }
built = built.collect { Object t -> ((Map) t) + [condition: every] }
}
Integer stays = ops.staysForSeconds == null ? null : (ops.staysForSeconds as Integer)
if (stays != null && stays > 0) {
built = built.collect { Object t ->
Map one = t
Map predicate = [type: 'deviceAttribute', ref: one.ref, attribute: one.attribute,
op: one.op ?: 'is', value: one.value]
Map dur = [kind: 'duration', seconds: stays, predicate: predicate]
if (one.condition != null) dur.condition = one.condition
return dur
}
}
String eventType = RM_TRIG_EVENT_TYPE[cap] as String
if (eventType != null) built.each { Object t -> if (((Map) t).kind == 'deviceAttribute') ((Map) t).eventType = eventType }
if (eventType != null && built.any { ((Map) it).kind != 'deviceAttribute' }) {
String shape = 'waits for a state to hold for a time'
return rmNo('RM_TRIG_UNMAPPED',
("This ${cap} trigger ${shape} and counts only ${eventType} events. HAI can limit a trigger " +
"to ${eventType} events only when it fires on the change itself, so this one is not copied. " +
"Build it in HAI without the ${eventType} limit if that is acceptable, or keep the rule in " +
'Rule Machine.').toString(), trig.index)
}
return [ok: true, triggers: built]
}
Map rmTrigAtTime(Map ops, Object index) {
Map at = (ops.at instanceof Map) ? ops.at : null
if (at == null) {
return rmNo('RM_TRIG_TIME', 'This time trigger does not say what time.', index)
}
String kind = at.kind as String
Map out = [kind: 'schedule']
if (kind == 'clock') {
String hhmm = rmWallClock(at.at)
if (hhmm == null) {
return rmNo('RM_TRIG_TIME_FORM',
("HAI does not recognise '${at.at}' as a time of day, so this time trigger is not " +
'copied. Set the time again in Rule Machine and scan, or build the trigger in HAI.').toString(), index)
}
out.at = hhmm
} else if (kind == 'sunrise' || kind == 'sunset') {
out.at = kind
Integer off = at.offsetMinutes == null ? null : (at.offsetMinutes as Integer)
if (off != null && off != 0) out.offsetMinutes = off
} else {
return rmNo('RM_TRIG_TIME_KIND',
("HAI does not know the time kind '${kind}'.").toString(), index)
}
if (ops.date != null) {
String date = ops.date as String
if (!(date ==~ /\d{4}-\d{2}-\d{2}/) && !(date ==~ /\d{2}-\d{2}/)) {
return rmNo('RM_TRIG_TIME_DATE',
"HAI does not recognise '${date}' as a date.".toString(), index)
}
out.date = date
}
return [ok: true, triggers: [out]]
}
Map rmTrigRulePaused(Map ops, Object index) {
List rules = (ops.rules instanceof List) ? ((List) ops.rules).findAll { (it as String)?.trim() } : []
if (rules.isEmpty() && "${ops.value ?: ''}".trim().isEmpty() && !(ops.rules instanceof List && !((List) ops.rules).isEmpty())) {
return [ok: true, triggers: [], unfinished: true]
}
if (rules.isEmpty()) {
return rmNo('RM_TRIG_DEVICE', 'This Rule paused trigger does not say which rule it watches. Pick the rule in Rule Machine and scan again.', index)
}
for (Object r : rules) {
if (!((r as String).trim() ==~ /\d+/)) {
return rmNo('RM_TRIG_DEVICE_ID',
"This Rule paused trigger names the rule '${r}' rather than by its number.".toString(), index)
}
}
String v = ops.value as String
if (v != 'true') {
return rmNo('RM_TRIG_VALUE',
("This Rule paused trigger stores '${v}' where HAI expects 'true' (fires when the rule is " +
"paused), so what it fires on is not known. Build the trigger in HAI with \"paused\" or " +
'"resumed" as you intend.').toString(), index)
}
return [ok: true, triggers: rules.collect { Object r ->
[kind: 'rulePaused', ref: ('rm:' + (r as String).trim()).toString(), value: true]
}]
}
Map rmTrigPeriodic(Map ops, Object index) {
if (ops.cron != null) {
String published = (ops.cron as String).trim()
List f = published.split(/\s+/) as List
String cron = (f.size() == 7 && f[6] == '*') ? f[0..5].join(' ') : f.join(' ')
Map parsed = timeCronParse(cron)
if (parsed.error) {
return rmNo('RM_TRIG_PERIODIC',
("Rule Machine schedules this with '${published}', which HAI cannot read (${parsed.error}), " +
'so it will not guess the times. Build the schedule in HAI.').toString(), index)
}
return [ok: true, triggers: [[kind: 'periodic', cron: cron]]]
}
String period = (ops.period as String)
Integer every = ops.every == null ? null : (ops.every as Integer)
if (period == null) return rmNo('RM_TRIG_PERIODIC', 'This periodic trigger has no period.', index)
switch (period) {
case 'Seconds':
if (every == null || every < 1 || every > 59) {
return rmNo('RM_TRIG_PERIODIC_EVERY',
"A trigger every ${every} seconds is not something HAI can schedule.".toString(), index)
}
return [ok: true, triggers: [[kind: 'periodic', cron: "*/${every} * * * * ?".toString()]]]
case 'Minutes':
if (every == null || every < 1 || every > 59) {
return rmNo('RM_TRIG_PERIODIC_EVERY',
"A trigger every ${every} minutes is not something HAI can schedule.".toString(), index)
}
return [ok: true, triggers: [[kind: 'periodic', cron: "0 */${every} * * * ?".toString()]]]
case 'Hourly':
if (ops.startingTime != null) {
String hhmm = ops.startingTime as String
if (!(hhmm ==~ /\d{1,2}:\d{2}/)) {
return rmNo('RM_TRIG_PERIODIC_STARTING_TIME',
"HAI does not recognise '${hhmm}' as the time an hourly schedule starts at.".toString(), index)
}
int min = (hhmm.split(':')[1] as int)
int hour = (hhmm.split(':')[0] as int)
if (every != null && every > 23) {
return rmNo('RM_TRIG_PERIODIC_EVERY', "A trigger every ${every} hours is not something HAI can schedule.".toString(), index)
}
int n = (every == null || every < 1) ? 1 : every
return [ok: true, triggers: [[kind: 'periodic', cron: "0 ${min} ${hour}/${n} * * ?".toString()]]]
}
String hours = (every == null || every <= 1) ? 'every hour' : "every ${every} hours".toString()
return rmNo('RM_TRIG_PERIODIC_STARTING_TIME',
("This runs ${hours} with no starting time, and Automation Map published no Rule Machine " +
'schedule for it (a paused rule has none). Rule Machine starts this schedule at the hour ' +
'after the rule was saved, and does not wrap past midnight, so it runs only from that hour ' +
'until the end of each day. HAI is not told that hour, so it will not guess it. Resume the ' +
'rule or set a starting time in Rule Machine and scan again, or build the schedule in HAI.').toString(), index)
case 'Daily':
if (ops.startingTime == null || !((ops.startingTime as String) ==~ /\d{1,2}:\d{2}/)) {
return rmNo('RM_TRIG_PERIODIC_STARTING_TIME', 'This daily schedule stores no time of day.', index)
}
if (every != null && (every < 0 || every > 31)) {
return rmNo('RM_TRIG_PERIODIC_EVERY', "A trigger every ${every} days is not something HAI can schedule.".toString(), index)
}
String[] hm = (ops.startingTime as String).split(':')
String dom = (every == null || every <= 1) ? '*' : "*/${every}".toString()
return [ok: true, triggers: [[kind: 'periodic', cron: "0 ${hm[1] as int} ${hm[0] as int} ${dom} * ?".toString()]]]
default:
return rmNo('RM_TRIG_PERIODIC_PERIOD',
("HAI has not been shown what Rule Machine stores for a '${period}' schedule, so " +
'it will not guess the times.').toString(), index)
}
}
Object rmTrigNumber(Object v) {
if (v instanceof Number) return v
String t = (v as String)?.trim()
if (t == null || !(t ==~ /-?\d+(\.\d+)?/)) return null
return t.contains('.') ? (t as BigDecimal) : (t as Integer)
}
@Field static final Map RM_COMPARATORS = [
'=' : 'is',
'*contains*' : 'contains',
'!=' : 'isNot',
'<>' : 'isNot',
'≠' : 'isNot',
'>' : 'above',
'<' : 'below',
'>=' : 'atLeast',
'<=' : 'atMost',
'is' : 'is',
'is not' : 'isNot',
'contains' : 'contains',
'between' : 'between',
'not between' : 'notBetween',
]
Map rmExprVerdict(Map expression) {
if (expression == null) return [ok: true, tokens: [], empty: true]
List tokens = (expression.tokens instanceof List) ? expression.tokens : null
if (tokens == null) {
return rmNo('RM_EXPR_SHAPE', 'Automation Map did not give this expression as a list of terms.')
}
if (tokens.isEmpty()) return [ok: true, tokens: [], empty: true]
String eval = expression.evaluation as String
if (eval != null && eval != RM_EVAL_WALK) {
return rmNo('RM_EXPR_EVALUATION',
("Automation Map says this rule's conditions are evaluated as '${eval}', and HAI only " +
"knows how to reproduce '${RM_EVAL_WALK}'.").toString())
}
List ops = tokens.findAll { rmIsOperator(it as String) }.collect { (it as String).toUpperCase() }
List unestablished = ops.findAll { it == 'NOT' }
if (!unestablished.isEmpty()) {
return rmNo('RM_EXPR_UNESTABLISHED',
("This rule combines its conditions with ${unestablished.unique().join(' and ')}, and " +
'how Rule Machine evaluates that has never been established. HAI will not guess at it.').toString())
}
Map levels = rmExprLevels(tokens)
if (levels.ok != true) return levels
return [ok: true, tokens: tokens, terms: levels.terms, empty: false]
}
Map rmExprLevels(List tokens) {
List outer = []
List stack = [outer]
for (Object t : tokens) {
String s = t as String
if (s == '(') {
List group = []
stack << group
continue
}
if (s == ')') {
if (stack.size() < 2 || ((List) stack[-1]).isEmpty()) {
return rmNo('RM_EXPR_SHAPE', "Automation Map gave this rule's conditions with brackets that do not pair up.")
}
List group = stack.remove(stack.size() - 1)
((List) stack[-1]) << group
continue
}
((List) stack[-1]) << s
}
if (stack.size() != 1) {
return rmNo('RM_EXPR_SHAPE', "Automation Map gave this rule's conditions with brackets that do not pair up.")
}
return [ok: true, terms: outer]
}
boolean rmIsOperator(String t) {
String u = (t ?: '').toUpperCase()
return u == 'AND' || u == 'OR' || u == 'NOT' || u == 'XOR'
}
Map rmExprNode(Map expression, Map byIndex) {
Map v = rmExprVerdict(expression)
if (v.ok != true) return v
List tokens = v.tokens
if (tokens.isEmpty()) return [ok: true, node: null]
return rmExprFold((List) v.terms, byIndex)
}
Map rmExprFold(List terms, Map byIndex) {
List operands = []
List operators = []
String pending = null
for (Object t : terms) {
Map leaf
if (t instanceof List) {
Map inner = rmExprFold((List) t, byIndex)
if (inner.ok != true) return inner
leaf = inner.node
} else {
String s = t as String
if (rmIsOperator(s)) { pending = s.toUpperCase(); continue }
leaf = byIndex.get(s) ?: byIndex.get(s?.toString())
if (leaf == null) {
return rmNo('RM_EXPR_MISSING_TERM',
"This rule's conditions refer to condition ${s}, which Automation Map did not give.".toString())
}
}
if (!operands.isEmpty()) operators << (pending ?: 'AND')
operands << leaf
}
if (operands.isEmpty()) return [ok: true, node: null]
List built = []
Map node = rmExprChain(operands, operators, 0, operands[0], built)
if ((operators as Set).size() > 1) node.rmGrouping = true
return [ok: true, node: node]
}
Map rmExprChain(List operands, List operators, int i, Map acc, List built) {
if (i >= operators.size()) return acc
String op = operators[i] as String
Map next = operands[i + 1]
if (op == 'XOR') {
Map x = (built.any { it.is(acc) } && acc.type == 'xor') ? [type: 'xor', of: ((List) acc.of) + [next]]
: [type: 'xor', of: [acc, next]]
built << x
return rmExprChain(operands, operators, i + 1, x, built)
}
String type = op == 'OR' ? 'any' : 'all'
Map rest = rmExprChain(operands, operators, i + 1, next, built)
Map node = (built.any { it.is(rest) } && rest.type == type) ? [type: type, of: [acc] + rest.of]
: [type: type, of: [acc, rest]]
built << node
return node
}
Map rmCondition(Map cond) {
if (cond == null) return rmNo('RM_COND_MISSING', 'There is no condition here to translate.')
String cap = cond.capability as String
Map ops = (cond.operands ?: [:])
String anyAll = rmCondAnyAll(cond)
if (anyAll != null && (ops.anyAll as String) != anyAll) ops = ops + [anyAll: anyAll]
Map out
switch (cap) {
case 'Between two times':
case 'Time of day':
out = rmTimeWindow(ops)
break
case 'Between two dates':
out = rmDateRange(ops)
break
case 'Days of week':
case 'Days of Week':
out = rmDayOfWeek(ops)
break
case 'On a Day':
Map onDay = rmDatePoint((Map) ops.date, 'day')
out = onDay.ok != true ? onDay : [ok: true, node: [type: 'dateRange', from: onDay.at, to: onDay.at]]
break
case 'Mode':
out = rmMode(ops)
break
case 'Variable':
out = rmVariable(ops)
break
case 'Private Boolean':
out = rmPrivateBoolean(ops)
break
case 'Custom Attribute':
out = rmCustomAttribute(ops)
break
default:
String attr = RM_CAPABILITY_ATTR[cap] as String
out = attr == null
? rmNo('RM_COND_UNMAPPED', "HAI has no mapping for the condition '${cap}'.".toString())
: rmDeviceAttribute(ops, attr)
}
if (out.ok != true) return out
Map node = out.node
if (cond.negated == true) node = [type: 'not', of: node]
return [ok: true, node: node, index: cond.index]
}
String rmCondAnyAll(Map cond) {
Map ops = (cond.operands ?: [:])
String said = (ops.anyAll as String)?.trim()?.toLowerCase()
if (said in ['all', 'true']) return 'all'
if (said in ['any', 'false']) return 'any'
Map raw = (cond.raw instanceof Map) ? cond.raw : [:]
String n = cond.index as String
if (n == null) return null
Object v = raw.containsKey('AllrDev_' + n) ? raw.get('AllrDev_' + n) : raw.get('AllrDev' + n)
if (v == null) return null
return (v as String).trim().toLowerCase() == 'true' ? 'all' : 'any'
}
Map rmTimeWindow(Map ops) {
String mode = ops.mode as String
if (mode == 'at') {
return rmNo('RM_TIME_INSTANT',
("This condition is true at one time (${((Map) (ops.from ?: [:])).at}) rather than " +
'between two. HAI has no condition for a single instant, so it is left out rather ' +
'than widened into a window Rule Machine did not ask for.').toString())
}
if (mode != null && mode != 'between') {
return rmNo('RM_TIME_MODE', "HAI does not know the time condition kind '${mode}'.".toString())
}
Map from = rmTimePoint((Map) ops.from, 'from')
if (from.ok != true) return from
Map to = rmTimePoint((Map) ops.to, 'to')
if (to.ok != true) return to
Map node = [type: 'timeWindow', from: from.at, to: to.at]
if (from.offset != null) node.fromOffsetMinutes = from.offset
if (to.offset != null) node.toOffsetMinutes = to.offset
return [ok: true, node: node]
}
String rmWallClock(Object raw) {
String at = (raw as String)?.trim()
if (at == null) return null
java.util.regex.Matcher iso = (at =~ /^\d{4}-\d{2}-\d{2}[T ](\d{1,2}:\d{2})/)
if (iso.find()) at = iso.group(1)
if (!(at ==~ /\d{1,2}:\d{2}/)) return null
List hm = at.tokenize(':')
int h = hm[0] as int, m = hm[1] as int
if (h > 23 || m > 59) return null
return String.format('%02d:%02d', h, m)
}
Map rmTimePoint(Map p, String which) {
if (p == null) return rmNo('RM_TIME_MISSING', "This time condition has no ${which} time.".toString())
String kind = p.kind as String
Integer offset = p.offsetMinutes == null ? null : (p.offsetMinutes as Integer)
if (kind == 'sunrise' || kind == 'sunset') return [ok: true, at: kind, offset: offset]
if (kind == 'clock') {
String at = rmWallClock(p.at)
if (at == null) {
return rmNo('RM_TIME_FORM',
"HAI does not recognise '${p.at}' as a time of day.".toString())
}
return [ok: true, at: at, offset: offset]
}
return rmNo('RM_TIME_KIND', "HAI does not know the time kind '${kind}'.".toString())
}
Map rmDateRange(Map ops) {
Map from = rmDatePoint((Map) ops.from, 'from')
if (from.ok != true) return from
Map to = rmDatePoint((Map) ops.to, 'to')
if (to.ok != true) return to
Map dates = [type: 'dateRange', from: from.at, to: to.at]
Object rawFrom = ((Map) (ops.from ?: [:])).at, rawTo = ((Map) (ops.to ?: [:])).at
boolean hasFrom = rawFrom != null && (rawFrom as String).trim(), hasTo = rawTo != null && (rawTo as String).trim()
if (!hasFrom && !hasTo) return [ok: true, node: dates]
String fromAt = hasFrom ? rmWallClock(rawFrom) : null, toAt = hasTo ? rmWallClock(rawTo) : null
if ((hasFrom && fromAt == null) || (hasTo && toAt == null)) {
return rmNo('RM_TIME_FORM', "HAI does not recognise '${fromAt == null ? rawFrom : rawTo}' as a time of day.".toString())
}
if (!hasFrom || !hasTo) {
return rmNo('RM_DATE_FORM', ('This date range gives a time at only one end. What Rule Machine does then has not ' +
'been measured, so it is left for a person.'))
}
if (from.at != to.at || from.at instanceof Map) {
return rmNo('RM_DATE_FORM', ("This date range runs from ${rmDateText(from.at)} at ${fromAt} to ${rmDateText(to.at)} " +
"at ${toAt}. Across several dates that can mean one continuous period or those " +
'hours on each day, and HAI has not been shown which, so it is left for a person.').toString())
}
if (fromAt >= toAt) {
return rmNo('RM_DATE_FORM', ("This date range ends (${toAt}) no later than it starts (${fromAt}) on the same date, " +
'so it is never true. Check the rule in Rule Machine.').toString())
}
return [ok: true, node: [type: 'all', of: [dates, [type: 'timeWindow', from: fromAt, to: toAt]]]]
}
String rmDateText(Object at) { at instanceof Map ? "the date in ${((Map) at).ref}".toString() : at as String }
Map rmDatePoint(Map p, String which) {
if (p == null) return rmNo('RM_DATE_MISSING', "This date condition has no ${which} date.".toString())
if (p.variable != null) return [ok: true, at: [ref: p.variable as String]]
String form = p.dateType as String
if (form != null && form != 'mm-dd') {
return rmNo('RM_DATE_FORM', "HAI does not know the ${which} date form '${form}'.".toString())
}
if (p.month == null || p.day == null) {
return rmNo('RM_DATE_FORM', "HAI does not recognise the ${which} date on this condition.".toString())
}
return [ok: true, at: String.format('%02d-%02d', (p.month as String) as int, (p.day as String) as int)]
}
Map rmDayOfWeek(Map ops) {
List days = (ops.days instanceof List) ? ops.days : null
if (days == null || days.isEmpty()) return rmNo('RM_DAYS_MISSING', 'This day condition names no days.')
List out = []
for (Object d : days) {
String k = RM_DAYS[(d as String)?.toLowerCase()] as String
if (k == null) return rmNo('RM_DAYS_NAME', "HAI does not recognise the day '${d}'.".toString())
out << k
}
return [ok: true, node: [type: 'dayOfWeek', days: out]]
}
Map rmMode(Map ops) {
List modes = (ops.modes instanceof List) ? ops.modes : null
if (modes == null || modes.isEmpty()) return rmNo('RM_MODE_MISSING', 'This mode condition names no modes.')
if ((ops.anyAll as String) == 'all' && modes.size() > 1) {
return rmNo('RM_MODE_ALL',
("This condition asks for the hub to be in ${modes.size()} modes at once, which cannot " +
'happen. Check the rule in Rule Machine.').toString())
}
List names = modes.collect { it as String }
if (names.size() == 1) return [ok: true, node: [type: 'mode', value: names[0]]]
return [ok: true, node: [type: 'any', of: names.collect { [type: 'mode', value: it] }]]
}
Map rmVariable(Map ops) {
String name = ops.name as String
if (name == null) return rmNo('RM_VAR_MISSING', 'This variable condition names no variable.')
Map op = rmComparator(ops.comparator as String)
if (op.ok != true) return op
Map vin = ops.value instanceof Map ? ops.value : null
if (vin?.variable) {
String other = (vin.variable as String).trim().replaceAll(/\.$/, '')
return [ok: true, node: [type: 'variable', ref: (RM_HUB_VARIABLE_PREFIX + name).toString(), op: op.op,
value: [ref: (RM_HUB_VARIABLE_PREFIX + other).toString()], unknownAs: 'false']]
}
if (vin != null && vin.containsKey('literal') && vin.literal == null) {
return rmNo('RM_VALUE_MISSING', ("This condition compares ${name} with something Automation Map did not pass on " +
'(in Rule Machine it is usually another variable). Update Automation Map, scan again and assess it again.').toString())
}
Map value = rmValue(ops.value)
if (value.ok != true) return value
return [ok: true, node: [type: 'variable', ref: (RM_HUB_VARIABLE_PREFIX + name).toString(),
op: op.op, value: rmComparedValue(op.op as String, value.value), unknownAs: 'false']]
}
Map rmPrivateBoolean(Map ops) {
if (!(ops.value instanceof Boolean)) {
return rmNo('RM_PB_VALUE', 'This private boolean condition has no true or false to test against.')
}
String src = ops.source as String
if (src != null && src != 'private') {
return rmNo('RM_PB_SOURCE',
("This private boolean was read from '${src}', which mirrors the value rather than being " +
'it. HAI will not rebuild a rule from a mirror.').toString())
}
return [ok: true, node: [type: 'variable', ref: PRIVATE_BOOLEAN_ID, op: 'is', value: ops.value]]
}
Map rmCustomAttribute(Map ops) {
String attr = ops.attribute as String
if (attr == null) {
return rmNo('RM_ATTR_NAME', 'This condition names no attribute to test.')
}
return rmDeviceAttribute(ops, attr)
}
Map rmDeviceAttribute(Map ops, String attribute) {
Map got = rmDeviceRefs(ops, attribute)
if (got.ok != true) return got
List devices = got.refs
Map op = ops.comparator == null ? [ok: true, op: 'is'] : rmComparator(ops.comparator as String)
if (op.ok != true) return op
Map value = rmValue(ops.value)
if (value.ok != true) return value
Map node = [type: 'deviceAttribute', attribute: attribute, op: op.op,
value: rmComparedValue(op.op as String, value.value), unknownAs: 'false']
if (devices.size() == 1) {
node.ref = devices[0] as String
} else {
node.refs = devices.collect { it as String }
node.match = (ops.anyAll as String) == 'all' ? 'all' : 'any'
}
return [ok: true, node: node]
}
Map rmDeviceRefs(Map ops, String what) {
List ids = (ops.devices instanceof List && !((List) ops.devices).isEmpty() && ((List) ops.devices).every { it instanceof Map })
? ((List) ops.devices).collect { ((Map) it).id }.findAll { it != null }
: ((ops.deviceIds instanceof List) ? ops.deviceIds : null)
if (ids == null || ids.isEmpty()) {
List named = (ops.devices instanceof List) ? ops.devices : []
return named.isEmpty()
? rmNo('RM_ATTR_DEVICE', "This ${what} condition does not say which devices it tests.".toString())
: rmNo('RM_ATTR_DEVICE_NAME',
("This ${what} condition names its devices (${named.take(3).join(', ')}) without " +
'identifying them. HAI binds a device by id, because two devices can share a name and ' +
'renaming one would break the rule without saying so.').toString())
}
List bad = ids.findAll { !((it as String) ==~ /(dev:)?\d+/) }
if (!bad.isEmpty()) {
return rmNo('RM_ATTR_DEVICE_ID', "HAI does not recognise ${bad.take(3).join(', ')} as a device.".toString())
}
return [ok: true, refs: ids.collect { String d = it as String; d.startsWith('dev:') ? d : 'dev:' + d }]
}
Object rmComparedValue(String op, Object value) {
if (!(op in ['above', 'below', 'atLeast', 'atMost', 'between', 'notBetween'])) return value
if (value instanceof Number) return value
String t = (value as String)?.trim()
if (t == null || !(t ==~ /-?\d+(\.\d+)?/)) return value
return t.contains('.') ? (t as BigDecimal) : (t as Integer)
}
Map rmComparator(String raw) {
String key = (raw ?: '').trim()
String op = RM_COMPARATORS[key] ?: RM_COMPARATORS[key.toLowerCase()]
if (op == null) {
return rmNo('RM_COMPARATOR',
("HAI does not know the comparison '${raw}'. It is left alone rather than treated as " +
'an equality, which would change what the rule tests for without saying so.').toString())
}
return [ok: true, op: op]
}
Map rmValue(Object v) {
if (v == null) return rmNo('RM_VALUE_MISSING', 'This condition has nothing to compare against.')
Map m = v instanceof Map ? v : null
if (m == null) return [ok: true, value: v]
if (m.containsKey('literal')) return [ok: true, value: m.literal]
if (m.variable != null) return [ok: true, value: [ref: m.variable as String]]
if (m.device != null && m.attribute != null) {
return [ok: true, value: [ref: m.device as String, attribute: m.attribute as String]]
}
return rmNo('RM_VALUE_FORM', 'HAI does not recognise what this condition compares against.')
}
String rmActCondSlot(Object raw) {
String t = raw == null ? '' : (raw as Object).toString().trim()
if (!(t ==~ /\d+/)) return t ? t : null
return (t as BigInteger) > 0 ? (t as BigInteger).toString() : null
}
Map rmConditions(Map detailRule, Set actionConditions = null) {
if (detailRule == null) return rmNo('RM_RULE_MISSING', 'Automation Map holds no detail for this rule.')
Map unread = rmUnreadable(detailRule)
if (unread != null) return unread
List conds = (detailRule.conditions instanceof List) ? detailRule.conditions : []
Map exprs0 = (detailRule.expressions instanceof Map) ? detailRule.expressions : [:]
Set referenced = [] as Set
exprs0.each { Object k, Object v ->
((List) (((Map) v)?.tokens ?: [])).each { Object t ->
if (!rmIsOperator(t as String)) referenced << (t as String)
}
}
if (actionConditions != null) referenced.addAll(actionConditions)
Map byIndex = [:]
for (Object o : conds) {
Map c = o
String idx = (c.index as Object)?.toString()
if (!referenced.contains(idx)) continue
Map t = rmCondition(c)
if (t.ok != true) return t
byIndex.put(idx, t.node)
}
Map required = null
Map byAction = [:]
Map byActionRefused = [:]
for (Object k : exprs0.keySet()) {
String owner = k as String
Map r = rmExprNode((Map) exprs0.get(k), byIndex)
if (owner == '0') {
if (r.ok != true) return r
required = r.node
continue
}
if (r.ok != true) byActionRefused.put(owner, r) else byAction.put(owner, r.node)
}
return [ok: true, node: required, required: required, byAction: byAction, byActionRefused: byActionRefused,
byCondition: byIndex]
}
List rmUnapprovedDevices(Map detailRule, Collection allowed) {
if (allowed == null) return []
Set ok = allowed.collect { String a = it as String; a.startsWith('dev:') ? a.substring(4) : a } as Set
return rmDevicesNamed(detailRule).findAll { Object k, Object v ->
String id = k as String
return (id ==~ /\d+/) && !ok.contains(id)
}.values().toList().sort()
}
List rmUnapprovedDeviceIds(Map detailRule, Collection allowed) {
if (allowed == null) return []
Set ok = allowed.collect { String a = it as String; a.startsWith('dev:') ? a.substring(4) : a } as Set
Map named = rmDevicesNamed(detailRule)
return named.keySet().collect { it as String }.findAll { String id -> (id ==~ /\d+/) && !ok.contains(id) }
.sort { String id -> named[id] as String }
}
String rmRendered(Map detailRule, Map node) {
if (node == null) return 'always'
Map refs = [:]
rmDevicesNamed(detailRule).each { Object id, Object name ->
if ((id as String) ==~ /\d+/) refs.put('dev:' + (id as String), [kind: 'device', id: 'dev:' + (id as String), name: name as String])
}
return renderCondition([refs: refs], node)
}
Map rmCoupling(Map detailRule, List allRules, Map idx = null) {
Map out = [outbound: [], inbound: []]
if (detailRule == null) return out
String me = (detailRule.id as String)
String meBare = me?.startsWith('a') ? me.substring(1) : me
Closure nameOf = { String id ->
String bare = id?.startsWith('a') ? id.substring(1) : id
Map hit = idx != null ? rmFirstById((Map) idx.byId, [id, 'a' + bare, bare])
: (allRules ?: []).find { Object o ->
String rid = ((Map) o).id as String
return rid == id || rid == 'a' + bare || rid == bare
}
return hit == null ? id : ((hit.name as String) ?: id)
}
Set outIds = [] as Set
((List) (detailRule.steps ?: [])).each { Object so ->
((List) (((Map) so).ruleTargets ?: [])).each { Object t -> outIds << (t as String) }
}
out.outbound = outIds.findAll { it != meBare && it != me }.collect { nameOf(it as String) }.sort()
Set inIds = [] as Set
Set pbIds = [] as Set
Set pbOnlyIds = [] as Set
Set repairIds = [] as Set
List callers = idx != null ? (((Map) idx.callers).get(meBare) ?: []) : (allRules ?: [])
callers.each { Object ro ->
Map other = ro
if ((other.id as String) == me) return
List hits = ((List) (other.steps ?: [])).findAll { Object so ->
((List) (((Map) so).ruleTargets ?: [])).any { Object t -> (t as String) == meBare }
}
if (hits.isEmpty()) return
String name = (other.name as String) ?: (other.id as String)
inIds << name
Closure setsPb = { Object so -> ((List) (((Map) so).constructs ?: [])).contains('action:getSetPrivateBoolean') }
if (hits.any(setsPb)) pbIds << name
if (hits.every(setsPb)) pbOnlyIds << name
if (hits.every { Object so -> rmSetsPbTrue((Map) so) } && rmRestartOnly(other)) repairIds << name
}
out.inbound = inIds.toList().sort()
out.inboundPb = pbIds.toList().sort()
out.inboundPbOnly = pbOnlyIds.toList().sort()
out.inboundRestartRepair = repairIds.toList().sort()
return out
}
Map rmRulesIndex(List allRules) {
Map byId = [:]
Map callers = [:]
((List) (allRules ?: [])).eachWithIndex { Object ro, int i ->
Map r = ro
String id = r.id as String
if (id != null && !byId.containsKey(id)) byId.put(id, [pos: i, rule: r])
Set seen = [] as Set
((List) (r.steps ?: [])).each { Object so ->
((List) (((Map) so).ruleTargets ?: [])).each { Object t ->
String k = t as String
if (seen.add(k)) ((List) (callers[k] ?: (callers[k] = []))) << r
}
}
}
return [byId: byId, callers: callers]
}
Map rmFirstById(Map byId, List ids) {
Map best = null
ids.each { Object k ->
Map e = k == null ? null : byId.get(k as String)
if (e != null && (best == null || (e.pos as int) < (best.pos as int))) best = e
}
return best == null ? null : best.rule
}
boolean rmSetsPbTrue(Map step) {
if (step == null) return false
List cons = (step.constructs ?: [])
return cons == ['action:getSetPrivateBoolean'] &&
((step.label ?: '') as String).trim().equalsIgnoreCase('Set Private Boolean True')
}
boolean rmRestartOnly(Map detailRule) {
List trig = (detailRule?.triggers ?: [])
if (trig.isEmpty()) return false
return trig.every { Object to ->
Map t = to
return (t.capability as String) == 'Location Event' && ((Map) (t.operands ?: [:])).value == 'systemStart'
}
}
Set rmRestartRepairTargets(Map detailRule) {
if (detailRule == null || !rmRestartOnly(detailRule)) return [] as Set
Set yes = [] as Set, no = [] as Set
((List) (detailRule.steps ?: [])).each { Object so ->
Map s = so
boolean fix = rmSetsPbTrue(s)
((List) (s.ruleTargets ?: [])).each { Object t -> (fix ? yes : no) << (t as String) }
}
yes.removeAll(no)
return yes
}
Map rmAction(Map act, Map ruleCtx = null) {
if (act == null) return rmNo('RM_ACT_MISSING', 'There is no action here to translate.')
if (act.disabled == true) {
return [ok: true, skipped: true, index: act.index,
why: ("This action is turned off in Rule Machine, so it is left out. It is kept in the " +
'rule there and shown as "Disabled:", which is easy to read as part of the rule.').toString()]
}
if (!RM_ACT_METHODS.contains(act.method as String)) {
return rmNo('RM_ACT_UNSUPPORTED',
"HAI has no mapping for the action '${act.method ?: 'unnamed'}'.".toString(), act.index)
}
if (act.supported != true) {
if ((act.method as String) == 'getSetVariable') {
return rmNo('RM_ACT_UNSUPPORTED',
('Automation Map could not read how this Set Variable is set up: it is usually a string operation ' +
'such as Replace string, Remove string or Token (only Set string and Device attribute are ' +
'decoded so far), so HAI cannot copy it. HAI\'s Set variable step has replace, remove, token, ' +
'length, lower case and URL encode and decode: build this step in HAI with the matching ' +
'operation, or keep the rule in Rule Machine.').toString(), act.index)
}
return rmNo('RM_ACT_UNSUPPORTED',
("Automation Map could not read how this '${act.method ?: 'unnamed'}' action is set up - it " +
'is a form of the action it has not learned yet - so HAI cannot copy it. Build this step ' +
'in HAI, or keep the rule in Rule Machine.').toString(), act.index)
}
Map ops = (act.operands ?: [:])
Map out
switch (act.method as String) {
case 'getOnOffSwitch': out = rmActSwitch(ops); break
case 'getDelay': out = rmActDelay(ops); break
case 'getSetPrivateBoolean': out = rmActPrivateBoolean(ops, ruleCtx); break
case 'getMsg': out = rmActMessage(ops); break
case 'getLogMsg': out = rmActLog(ops); break
case 'getDefinedAction': out = rmActDefined(ops); break
case 'getCapture': out = rmActCapture(ops); break
case 'getRestore': out = rmActRestore(ruleCtx); break
case 'getSetColor': out = rmActSetColor(ops); break
case 'getSetVariable': out = rmActSetVariable(ops); break
case 'getSetColorTemp': out = rmActColorTemp(ops); break
case 'getSetVolume': out = rmActVolume(ops); break
case 'getRuleActions':
case 'getStopActions':
case 'getPauseResumeRules': out = rmActRuleControl(act.type as String, ops, ruleCtx); break
case 'getSetDimmer': out = rmActSetLevel(ops); break
case 'getAdjustDimmer': out = rmActAdjustLevel(ops); break
case 'getFlashSwitch':
case 'getRefreshSwitch':
case 'getPollSwitch': out = rmActPlainCommand(act.method as String, ops); break
case 'getChime': out = rmActChime(ops); break
case 'getSetMode': out = rmActSetMode(ops); break
case 'getComment': out = rmActComment(ops); break
case 'getHTTPPost': out = rmActHttpPost(ops, ruleCtx); break
case 'getOCGarage': out = rmActGarage(ops); break
case 'getToggleSwitch': out = rmActSwitch(ops); break
case 'getToggleDimmer': out = rmActToggleLevel(ops); break
case 'getStopDimmer': out = rmActDeviceCommand(ops, 'stopLevelChange', 'dimmer'); break
case 'getShadePosition': out = rmActShadePosition(ops); break
case 'getAdjustFan': out = rmActDeviceCommand(ops, 'cycleSpeed', 'fan'); break
case 'getExitRule': out = [ok: true, steps: [[type: 'exit']]]; break
case 'getStopRepeat': out = [ok: true, steps: [[type: 'stopRepeat']]]; break
case 'getHTTPGet': out = rmActHttpPost(ops + [method: 'get'], ruleCtx); break
case 'getPingIP': out = rmActPing(ops); break
case 'getWriteLocalFile':
case 'getAppendLocalFile':
case 'getDeleteLocalFile': out = rmActFile(ops); break
case 'getRLDimmer': out = rmActDirected(ops, ['startLevelChange'], 'dimmer'); break
case 'getRLShade': out = rmActDirected(ops, ['openShade', 'closeShade'], 'shade'); break
case 'getOCValve': out = rmActDirected(ops, ['openValve', 'closeValve'], 'valve'); break
case 'getSetHSM': out = rmActHsm(ops); break
case 'getStopShade': out = rmActDirected(ops, ['stopPositionChange'], 'shade'); break
case 'getLULock': out = rmActDirected(ops, ['lock', 'unlock'], 'lock'); break
case 'getMuteUnmute': out = rmActDirected(ops, ['mute', 'unmute'], 'speaker'); break
case 'getFanSpeed': out = rmActFanSpeed(ops); break
case 'getPushButton': out = rmActPushButton(ops); break
case 'getFadeDimmer':
case 'getFadeCT': out = rmActFadeTo(ops); break
case 'getToggleColor': out = rmActToggleColor(ops); break
case 'getToggleColorTemp': out = rmActToggleColorTemp(ops); break
case 'getCancelDelay': out = [ok: true, steps: [[type: 'cancelDelays']]]; break
case 'getStopFade': out = [ok: true, steps: [[type: 'stopGradual', what: 'level']]]; break
case 'getStopCTFade': out = [ok: true, steps: [[type: 'stopGradual', what: 'colorTemperature']]]; break
case 'getDisable': out = rmActDeviceEnabled(ops); break
case 'getActivateScene':
Map sc = rmActDevices(ops.devices, 'scene')
out = sc.ok != true ? sc : [ok: true, steps: [[type: 'command', refs: sc.refs, command: 'on']]]
break
case 'getSetMusicPlayer': out = rmActMusicPlayer(ops); break
case 'getSiren': out = rmActSiren(ops); break
case 'getSetThermostat': out = rmActThermostat(ops); break
case 'getModeSwitch':
case 'getChooseSwitch':
case 'getDimmersPerMode':
case 'getColorPerMode':
case 'getDelayPerMode':
case 'getPushButtonPerMode':
case 'getChooseButton':
case 'getColorTempPerMode':
case 'getActivateScenePerMode': out = rmActPerMode(act.method as String, ops); break
default:
out = rmNo('RM_ACT_UNSUPPORTED', "HAI has no mapping for the action '${act.method}'.".toString(), act.index)
}
if (out.ok != true) return out
List steps = out.steps
Map d = act.delay
if (d != null && (d.seconds as Integer) != null && (d.seconds as int) > 0) {
steps = [[type: 'later', seconds: d.seconds as int, actions: steps] + (d.cancelable == true ? [cancelable: true] : [:])]
}
return [ok: true, index: act.index, steps: steps]
}
Map rmActDevices(Object list, String what) {
List devs = (list instanceof List) ? list : []
if (devs.isEmpty()) return rmNo('RM_ACT_DEVICE', "This ${what} action names no devices.".toString())
List refs = []
for (Object o : devs) {
String id = o instanceof Map ? (((Map) o).id as String) : (o as String)
if (id == null || !(id ==~ /(dev:)?\d+/)) {
return rmNo('RM_ACT_DEVICE_ID',
("This ${what} action identifies a device as '${o instanceof Map ? ((Map) o).name : o}' " +
'rather than by id, and HAI binds devices by id.').toString())
}
refs << (id.startsWith('dev:') ? id : 'dev:' + id)
}
return [ok: true, refs: refs]
}
Map rmActSwitch(Map ops) {
Map got = rmActDevices(ops.devices, 'switch')
if (got.ok != true) return got
String cmd = ops.command as String
if (!(cmd in ['on', 'off', 'toggle'])) {
return rmNo('RM_ACT_COMMAND', "HAI does not know the switch command '${cmd}'.".toString())
}
if (ops.trackEventSwitch == true && ops.onlyIfCurrently == null && ops.useLastDevice != true && cmd != 'toggle') {
return [ok: true, steps: [[type: 'track', refs: got.refs, attribute: 'switch']]]
}
String only = ops.onlyIfCurrently == null ? null : (ops.onlyIfCurrently as String)
if (only != null && only in ['on', 'off'] && cmd != 'toggle' && ops.trackEventSwitch != true && ops.useLastDevice != true) {
if (only == 'on') return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd, onlyIfOn: true]]]
return [ok: true, steps: ((List) got.refs).collect { Object ref ->
[type : 'if',
condition: [type: 'deviceAttribute', ref: ref, attribute: 'switch', op: 'is', value: 'off'],
then : [[type: 'command', refs: [ref], command: cmd]]]
}]
}
if (ops.useLastDevice == true) {
return rmNo('RM_ACT_SWITCH_OPTION',
("This ${cmd} is marked to act on the device that triggered the rule, but Rule Machine's switch " +
'action has no "Use last event device" option (only Run Custom Action has one), so HAI does not ' +
'know what it means and leaves it for a person.').toString())
}
if (ops.onlyIfCurrently != null || ops.trackEventSwitch == true) {
String what = ops.onlyIfCurrently != null ? "commands only switches that are ${ops.onlyIfCurrently}".toString()
: 'tracks the switch that triggered the rule'
return rmNo('RM_ACT_SWITCH_OPTION',
("This ${cmd} ${what}. HAI cannot do that yet, and copying it as a plain ${cmd} would send it to " +
'every device listed, so it is left for a person.').toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd]]]
}
Map rmActDelay(Map ops) {
if (ops.variable != null) {
String name = (ops.variable as String).trim()
if (name.isEmpty()) return rmNo('RM_ACT_DELAY_VARIABLE', 'This delay takes its time from a variable it does not name.')
Map vstep = [type: 'wait', waitKind: 'delay', seconds: [ref: (RM_HUB_VARIABLE_PREFIX + name).toString(), unit: 'seconds']]
if (ops.cancelable == true) vstep.cancelable = true
return [ok: true, steps: [vstep]]
}
Integer secs = ops.seconds == null ? null : (ops.seconds as Integer)
if (secs == null) return rmNo('RM_ACT_DELAY', 'This delay does not say how long for.')
if (secs <= 0) {
return rmNo('RM_ACT_DELAY_ZERO',
("This delay is ${secs} seconds: either it was never set in Rule Machine, or Automation Map " +
'could not read its time. HAI waits at least 1 second, so it is not guessed. Set the delay ' +
'in Rule Machine (or remove it) and scan again.').toString())
}
Map step = [type: 'wait', waitKind: 'delay', seconds: secs]
if (ops.cancelable == true) step.cancelable = true
return [ok: true, steps: [step]]
}
List rmMeterOrder(List refs) {
int cap = 16
while (refs.size() > cap * 3 / 4) cap *= 2
Closure bucket = { Object r ->
long v = rmDevNum(r) as long
int h = (int) (v ^ (v >>> 32))
(h ^ (h >>> 16)) & (cap - 1)
}
return new ArrayList(refs).sort { Object a, Object b -> (bucket(a) <=> bucket(b)) ?: (rmDevNum(a) <=> rmDevNum(b)) }
}
Map rmActPrivateBoolean(Map ops, Map ruleCtx = null) {
if (!(ops.value instanceof Boolean)) {
return rmNo('RM_ACT_PB_VALUE', 'This action does not say what to set the private boolean to.')
}
List others = (ops.rules instanceof List) ? ops.rules : []
if (others.isEmpty()) {
return [ok: true, steps: [[type: 'setRuleBoolean', rules: ['self'], value: ops.value]]]
}
Map gone = rmGoneRules(others, ruleCtx)
if (gone != null) return gone
List targets = (ops.self == true ? ['self'] : []) + others.collect { ('rm:' + (it as String)).toString() }
return [ok: true, steps: [[type: 'setRuleBoolean', rules: targets, value: ops.value]]]
}
Map rmActMessage(Map ops) {
String text = ops.text as String
if (text == null || text.trim().isEmpty()) return rmNo('RM_ACT_MSG_TEXT', 'This message has no text.')
List steps = []
if (ops.notify instanceof List && !((List) ops.notify).isEmpty()) {
Map got = rmActDevices(ops.notify, 'notification')
if (got.ok != true) return got
steps << [type: 'command', refs: got.refs, command: 'deviceNotification', args: [text]]
}
if (ops.speak instanceof List && !((List) ops.speak).isEmpty()) {
Map got = rmActDevices(ops.speak, 'speech')
if (got.ok != true) return got
Integer vol = (ops.volume == null || (ops.volume as int) <= 0) ? null : (ops.volume as int)
Map step = [type: 'command', refs: got.refs, command: 'speak', args: [text]]
if (vol != null) step.args = [text, vol]
steps << step
}
if (steps.isEmpty()) return rmNo('RM_ACT_MSG_DEVICE', 'This message names nothing to say it on.')
return [ok: true, steps: steps]
}
Map rmActDefined(Map ops) {
String cmd = ops.command as String
if (cmd != null && RM_COMMAND_RENAMES.containsKey(cmd)) cmd = RM_COMMAND_RENAMES.get(cmd) as String
Map got
if (ops.useLastDevice == true) {
if (cmd == null || cmd.trim().isEmpty()) {
return rmNo('RM_ACT_DEFINED_COMMAND', 'This action does not say which command to run.')
}
Map risky = schemaOperation(cmd)
if (risky != null && risky.risk != null && risky.risk != 'none') {
return rmNo('RM_ACT_DEFINED_LAST_DEVICE',
("This runs ${cmd} on whichever device triggered the rule. HAI sends a command that can " +
'open, unlock or sound something only to a device the rule names, so it is not copied. ' +
'Name the device in Rule Machine and scan again, or keep the rule in Rule Machine.').toString())
}
got = [ok: true, refs: [RM_EVENT_DEVICE_KEY]]
} else {
got = rmActDevices(ops.devices, 'command')
if (got.ok != true) return got
}
if (cmd == null || cmd.trim().isEmpty()) {
return rmNo('RM_ACT_DEFINED_COMMAND', 'This action does not say which command to run.')
}
boolean modelled = schemaOperation(cmd) != null
Integer meterMs = null
Integer longGapSecs = null
if (ops.meterMillis != null) {
String gapText = (ops.meterMillis as String).trim()
Integer gap = (ops.meterMillis instanceof Number) ? ((Number) ops.meterMillis).intValue() :
(gapText.isInteger() ? gapText.toInteger() : null)
if (gap == null || gap < 0) {
return rmNo('RM_ACT_DEFINED_METER',
("This sends ${cmd} to its devices one at a time, and the gap between them (${ops.meterMillis}) " +
'is not a number of milliseconds HAI can read.').toString())
}
if (gap > 10000) longGapSecs = (int) Math.ceil(gap / 1000.0d)
else if (gap > 0) meterMs = gap
}
List args = []
List params = (ops.parameters instanceof List) ? ops.parameters : []
List sorted = new ArrayList(params).sort { Object a, Object b -> ((((Map) a).index ?: 0) as int) <=> ((((Map) b).index ?: 0) as int) }
for (Object o : sorted) {
Map prm = o
Map v = rmActParam(prm)
if (v.ok != true) return v
args << v.value
}
Map step = [type: 'command', refs: got.refs, command: cmd]
if (!args.isEmpty()) step.args = args
if (meterMs != null) {
step.meterMs = meterMs
step.refs = rmMeterOrder((List) got.refs)
}
if (!modelled) step.passthrough = true
if (!modelled && ((List) step.refs).size() == 1 && step.meterMs == null) {
Map one = [type: 'customCommand', ref: ((List) step.refs)[0], command: cmd]
if (step.args != null) one.args = step.args
step = one
}
if (longGapSecs != null) {
List order = rmMeterOrder((List) got.refs)
List steps = []
order.eachWithIndex { Object ref, int i ->
if (i > 0) steps << [type: 'wait', waitKind: 'delay', seconds: longGapSecs]
Map one = new LinkedHashMap(step)
one.remove('refs')
one.ref = ref
steps << one
}
return [ok: true, steps: steps]
}
return [ok: true, steps: [step]]
}
@Field static final Map RM_COMMAND_RENAMES = ['applyDefaultColorTemperature': 'applyDefault']
long rmDevNum(Object ref) {
String s = (ref as String) ?: ''
if (s.startsWith('dev:')) s = s.substring(4)
return s.isLong() ? s.toLong() : Long.MAX_VALUE
}
Map rmActParam(Map prm) {
String type = prm.type as String
Object raw = prm.value
if (raw == null) {
return rmNo('RM_ACT_PARAM_MISSING', "A parameter of this command has no value.")
}
if (type == 'string') return [ok: true, value: raw as String]
if (type == 'number' || type == 'decimal') {
String t = (raw as String)?.trim()
if (raw instanceof Number) return [ok: true, value: raw]
if (t == null || !(t ==~ /-?\d+(\.\d+)?/)) {
return rmNo('RM_ACT_PARAM_NUMBER',
("Rule Machine declares '${raw}' a ${type} and it is not one.").toString())
}
return [ok: true, value: type == 'decimal' || t.contains('.') ? (t as BigDecimal) : (t as Integer)]
}
return rmNo('RM_ACT_PARAM_TYPE',
("Rule Machine declares a parameter of this command to be '${type}', which HAI has not " +
'been shown.').toString())
}
Map rmActLog(Map ops) {
String text = ops.text as String
if (text == null) return rmNo('RM_ACT_LOG_TEXT', 'This log action has nothing to log.')
return [ok: true, steps: [[type: 'log', text: text]]]
}
Map rmActions(Map detailRule, List allRules = null, Collection hubAddresses = null) {
if (detailRule == null) return rmNo('RM_RULE_MISSING', 'Automation Map holds no detail for this rule.')
List acts = (detailRule.actions instanceof List) ? detailRule.actions : []
Map ruleCtx = [captured: rmCapturedRefs(acts)]
if (allRules != null) ruleCtx.knownRules = allRules.collect { rmBareId(((Map) it).id) } as Set
if (hubAddresses != null) ruleCtx.hubAddresses = hubAddresses
Set actionConds = acts.collect { rmActCondSlot(((Map) it).condition) }.findAll { it != null } as Set
Map conv = rmConditions(detailRule, actionConds)
if (conv.ok != true) return conv
Map byCondition = (conv.byCondition ?: [:])
Map byGroup = (conv.byAction ?: [:])
Map groupRefused = (conv.byActionRefused ?: [:])
List stack = []
Map frame = [kind: 'root', steps: []]
List skipped = []
for (Object o : acts) {
Map act = o
String branch = ((Map) (act.operands ?: [:])).branch as String
if (act.method == 'getWaitEvents' && act.disabled != true) {
Map w = rmActWaitEvents(act)
if (w.ok != true) return w
rmFrameAdd(frame, w.steps)
continue
}
if (act.method == 'getWaitRule' && act.disabled != true) {
Map w = rmActWaitRule(act, byGroup, groupRefused)
if (w.ok != true) return w
rmFrameAdd(frame, w.steps)
continue
}
if (act.method in ['getRepeat', 'getEndRepeat', 'getWhile', 'getUntil']) {
if (act.disabled == true) {
return rmNo('RM_ACT_BRANCH_DISABLED',
("The ${act.method == 'getRepeat' ? 'Repeat' : 'END-REP'} at step ${act.index} is turned off " +
'in Rule Machine. Leaving it out would change which steps repeat without the rule looking ' +
'any different.').toString(), act.index)
}
if (act.method == 'getRepeat' || act.method == 'getWhile') {
Map rp = act.method == 'getWhile' ? rmRepeatWhileOpen(act, acts, byGroup, groupRefused) : rmRepeatOpen(act, acts)
if (rp.ok != true) return rp
stack << frame
frame = [kind: 'repeat', step: rp.step, then: [], target: 'then']
continue
}
if (frame.kind != 'repeat') {
return rmNo('RM_ACT_BRANCH_UNBALANCED',
("Step ${act.index} is an ${act.method == 'getUntil' ? 'Until' : 'END-REP'} with no Repeat " +
'open before it. HAI will not guess which block it belongs to.').toString(), act.index)
}
Map rstep = frame.step
if (act.method == 'getUntil') {
if (rstep.repeatKind != 'every' || rstep.times != null) {
return rmNo('RM_ACT_BRANCH_UNBALANCED',
("The Until at step ${act.index} closes a Repeat that also has a count or is a " +
'Repeat While. HAI will not guess which of the two ends it.').toString(), act.index)
}
Map ucond = rmBranchCondition(act, byGroup, groupRefused)
if (ucond.ok != true) return ucond
rstep = [type: 'repeat', repeatKind: 'until', condition: ucond.node, everySeconds: rstep.everySeconds]
}
Map rbuilt = rstep + [steps: frame.then]
frame = stack.remove(stack.size() - 1)
rmFrameAdd(frame, [rbuilt])
continue
}
if (act.type != 'branch' || branch == null) {
Map r = rmAction(act, ruleCtx)
if (r.ok != true) return r
if (r.skipped == true) { skipped << [index: r.index, why: r.why]; continue }
String condSlot = rmActCondSlot(act.condition)
if (condSlot != null) {
Map gate = byCondition.get(condSlot)
if (gate == null) {
return rmNo('RM_ACT_BRANCH_EXPRESSION',
("The action at step ${act.index} only runs if condition ${act.condition} is true, and " +
'Automation Map does not hold that condition.').toString(), act.index)
}
rmFrameAdd(frame, [[type: 'if', condition: gate, then: r.steps]])
continue
}
rmFrameAdd(frame, r.steps)
continue
}
if (act.disabled == true) {
return rmNo('RM_ACT_BRANCH_DISABLED',
("The ${branch} at step ${act.index} is turned off in Rule Machine. HAI will not " +
'rebuild a rule around a disabled branch marker: leaving it out would change ' +
'which steps are conditional without the rule looking any different.').toString(),
act.index)
}
if (branch == 'if') {
Map got = rmBranchCondition(act, byGroup, groupRefused)
if (got.ok != true) return got
stack << frame
frame = [kind: 'if', condition: got.node, then: [], elseIf: [], otherwise: null, target: 'then']
continue
}
if (frame.kind != 'if') {
return rmNo('RM_ACT_BRANCH_UNBALANCED',
("Step ${act.index} is an ${branch} with no IF open before it. Rule Machine keeps " +
'markers that no longer pair up, and HAI will not guess which block this one ' +
'belongs to.').toString(), act.index)
}
if (branch == 'elseif') {
Map got = rmBranchCondition(act, byGroup, groupRefused)
if (got.ok != true) return got
((List) frame.elseIf) << [condition: got.node, then: []]
frame.target = 'elseIf'
continue
}
if (branch == 'else') {
if (frame.otherwise != null) {
return rmNo('RM_ACT_BRANCH_UNBALANCED',
"Step ${act.index} is a second ELSE in the same IF.".toString(), act.index)
}
frame.otherwise = []
frame.target = 'otherwise'
continue
}
Map built = [type: 'if', condition: frame.condition, then: frame.then]
if (!((List) frame.elseIf).isEmpty()) built.elseIf = frame.elseIf
if (frame.otherwise != null) built.otherwise = frame.otherwise
frame = stack.remove(stack.size() - 1)
rmFrameAdd(frame, [built])
}
while (frame.kind != 'root' && !stack.isEmpty()) {
Map built
if (frame.kind == 'repeat') {
built = ((Map) frame.step) + [steps: frame.then]
} else {
built = [type: 'if', condition: frame.condition, then: frame.then]
if (!((List) frame.elseIf).isEmpty()) built.elseIf = frame.elseIf
if (frame.otherwise != null) built.otherwise = frame.otherwise
}
frame = stack.remove(stack.size() - 1)
rmFrameAdd(frame, [built])
}
return [ok: true, steps: frame.steps, skipped: skipped, count: acts.size()]
}
Map rmRepeatOpen(Map act, List acts) {
Map ops = (act.operands ?: [:])
Object every = ops.everySeconds
if (!(every instanceof Number) || ((Number) every) < 1 || ((Number) every) > 86400) {
return rmNo('RM_ACT_PARAM_TYPE', "The Repeat at step ${act.index} does not store an interval from 1 second to a day.".toString(), act.index)
}
Map step = [type: 'repeat', repeatKind: 'every', everySeconds: ((Number) every).intValue()]
if (ops.times != null) {
if (!(ops.times instanceof Number) || ((Number) ops.times) < 1 || ((Number) ops.times) > 1000) {
return rmNo('RM_ACT_PARAM_TYPE', "The Repeat at step ${act.index} repeats '${ops.times}' times; HAI takes 1 to 1000.".toString(), act.index)
}
step.times = ((Number) ops.times).intValue()
}
if (ops.stoppable != true && acts.any { Map a = it; a.method == 'getStopRepeat' && a.disabled != true }) {
return rmNo('RM_ACT_PARAM_TYPE',
("The Repeat at step ${act.index} is not stoppable, but the rule has a Stop Repeating Actions. " +
'HAI stops every repeat of the rule at once, so it would stop this one too.').toString(), act.index)
}
return [ok: true, step: step]
}
Map rmRepeatWhileOpen(Map act, List acts, Map byGroup, Map groupRefused) {
Map cond = rmBranchCondition(act, byGroup, groupRefused)
if (cond.ok != true) return cond
Map ops = (act.operands ?: [:])
Map step = [type: 'repeat', repeatKind: 'while', condition: cond.node]
if (ops.everySeconds != null) {
if (!(ops.everySeconds instanceof Number) || ((Number) ops.everySeconds) < 1 || ((Number) ops.everySeconds) > 86400) {
return rmNo('RM_ACT_PARAM_TYPE', "The Repeat While at step ${act.index} does not store an interval from 1 second to a day.".toString(), act.index)
}
step.everySeconds = ((Number) ops.everySeconds).intValue()
}
if (acts.any { Map a = it; a.method == 'getStopRepeat' && a.disabled != true }) {
return rmNo('RM_ACT_PARAM_TYPE',
("The rule has a Stop Repeating Actions and a Repeat While at step ${act.index}. Whether Rule " +
'Machine stops a Repeat While has not been measured, and HAI stops every repeat.').toString(), act.index)
}
return [ok: true, step: step]
}
void rmFrameAdd(Map frame, List steps) {
if (frame.kind == 'root') { ((List) frame.steps).addAll(steps); return }
if (frame.target == 'otherwise') { ((List) frame.otherwise).addAll(steps); return }
if (frame.target == 'elseIf') {
List branches = frame.elseIf
((List) ((Map) branches[branches.size() - 1]).then).addAll(steps)
return
}
((List) frame.then).addAll(steps)
}
Map rmBranchCondition(Map act, Map byGroup, Map groupRefused) {
String group = (act.expressionGroup as Object)?.toString()
if (group == null) {
return rmNo('RM_ACT_BRANCH_NO_EXPRESSION',
"The branch at step ${act.index} does not say which condition it tests.".toString(),
act.index)
}
if (groupRefused.containsKey(group)) {
Map why = groupRefused.get(group)
return rmNo((why.code as String) ?: 'RM_ACT_BRANCH_EXPRESSION',
("The branch at step ${act.index} tests a condition HAI cannot translate: " +
"${why.message}").toString(), act.index)
}
Map node = byGroup.get(group)
if (node == null) {
return rmNo('RM_ACT_BRANCH_EXPRESSION',
("The branch at step ${act.index} tests expression ${group}, which Automation Map " +
'does not hold. The branch exists and its condition does not, so there is nothing ' +
'to rebuild it from.').toString(), act.index)
}
return [ok: true, node: node]
}
Map rmActCapture(Map ops) {
Map got = rmActDevices(ops.devices, 'capture')
if (got.ok != true) return got
return [ok: true, steps: [[type: 'capture', refs: got.refs]]]
}
Map rmActRestore(Map ruleCtx) {
List refs = (ruleCtx?.captured ?: [])
if (refs.isEmpty()) {
return rmNo('RM_ACT_RESTORE_NO_CAPTURE',
'This Restore has no Capture in the same rule to restore from, so there is nothing to put back.')
}
return [ok: true, steps: [[type: 'restore', refs: refs]]]
}
List rmCapturedRefs(List acts) {
LinkedHashSet refs = new LinkedHashSet()
(acts ?: []).each { Object o ->
Map a = o
if (a.method != 'getCapture' || a.disabled == true || a.supported != true) return
Map got = rmActDevices(((Map) (a.operands ?: [:])).devices, 'capture')
if (got.ok == true) refs.addAll((List) got.refs)
}
return refs.toList()
}
Map rmActSetColor(Map ops) {
Map got = rmActDevices(ops.devices, 'colour')
if (got.ok != true) return got
List fromVars = (ops.variableSourced instanceof List) ? ops.variableSourced : []
if (!fromVars.isEmpty()) {
return rmNo('RM_ACT_COLOR_VARIABLE',
("This colour takes its ${fromVars.join(' and ')} from a variable, and HAI cannot yet take a " +
'colour from a variable. Converting it as fixed values would change what the rule does.').toString())
}
if (!(ops.hue instanceof Number) || !(ops.saturation instanceof Number)) {
return rmNo('RM_ACT_COLOR_MODE',
("HAI has no conversion for the colour setting '${ops.colorMode ?: 'unknown'}' yet. A named colour " +
'and a custom HSB or RGB colour convert; other forms are left for a person rather than guessed.').toString())
}
List vals = [ops.hue, ops.saturation] + (ops.level instanceof Number ? [ops.level] : [])
if (vals.any { ((Number) it) < 0 || ((Number) it) > 100 }) {
return rmNo('RM_ACT_COLOR_RANGE', "HAI takes hue, saturation and level from 0 to 100, and this colour is ${vals}.".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setColor', args: vals]]]
}
Map rmActSetVariable(Map ops) {
String name = ((ops.name ?: '') as String).trim().replaceAll(/\.$/, '')
if (!name) return rmNo('RM_ACT_VAR_NAME', 'This Set Variable does not say which variable it sets.')
String ref = (RM_HUB_VARIABLE_PREFIX + name).toString()
Map val = (ops.value instanceof Map) ? ops.value : null
if (val == null) return rmNo('RM_ACT_VAR_VALUE', "This Set Variable does not say what to set ${name} to.".toString())
switch (val.kind as String) {
case 'boolean':
if (!(val.value instanceof Boolean)) break
return [ok: true, steps: [[type: 'setVariable', ref: ref, value: val.value]]]
case 'number':
case 'addNumber':
Object num = rmTrigNumber(val.value)
if (num == null) {
return rmNo('RM_ACT_VAR_NUMBER', "Rule Machine stores '${val.value}' for ${name}, which is not a number.".toString())
}
return [ok: true, steps: [val.kind == 'number' ? [type: 'setVariable', ref: ref, value: num]
: [type: 'setVariable', ref: ref, op: 'add', args: [num]]]]
case 'math':
String operator = (val.operator ?: '') as String
if (!(operator in ['+', '-', '*', '/', '%'])) {
return rmNo('RM_ACT_VAR_MATH', "HAI does not know the variable operation '${operator}'.".toString())
}
String left = ((val.left ?: '') as String).trim().replaceAll(/\.$/, '')
Map right = (val.right instanceof Map) ? val.right : [:]
Object b = right.containsKey('constant') ? rmTrigNumber(right.constant)
: (right.variable ? [ref: (RM_HUB_VARIABLE_PREFIX + ((right.variable as String).trim().replaceAll(/\.$/, ''))).toString()] : null)
if (!left || b == null) {
return rmNo('RM_ACT_VAR_MATH', "This variable sum for ${name} is missing an operand.".toString())
}
return [ok: true, steps: [[type: 'setVariable', ref: ref, op: 'math',
args: [[ref: (RM_HUB_VARIABLE_PREFIX + left).toString()], operator, b]]]]
case 'variable':
String src = ((val.variable ?: '') as String).trim().replaceAll(/\.$/, '')
if (!src) return rmNo('RM_ACT_VAR_VALUE', "This copies a variable into ${name} without naming which.".toString())
Map srcRef = [ref: (RM_HUB_VARIABLE_PREFIX + src).toString()]
Object off = val.offset == null ? 0 : rmTrigNumber(val.offset)
if (off == null) return rmNo('RM_ACT_VAR_NUMBER', "The offset '${val.offset}' for ${name} is not a number.".toString())
if (((Number) off).doubleValue() == 0d) return [ok: true, steps: [[type: 'setVariable', ref: ref, op: 'set', args: [srcRef]]]]
return [ok: true, steps: [[type: 'setVariable', ref: ref, op: 'math', args: [srcRef, '+', off]]]]
case 'string':
if (val.value == null) break
return [ok: true, steps: [[type: 'setVariable', ref: ref, op: 'set', args: [val.value as String]]]]
case 'deviceAttribute':
Map got = rmActDevices(val.devices, 'variable source')
if (got.ok != true) return got
if (((List) got.refs).size() != 1 || !val.attribute) {
return rmNo('RM_ACT_VAR_DEVICE', "This sets ${name} from a device reading HAI cannot pin to one device and attribute.".toString())
}
return [ok: true, steps: [[type: 'setVariable', ref: ref, op: 'set',
args: [[ref: ((List) got.refs)[0], attribute: val.attribute as String]]]]]
}
return rmNo('RM_ACT_VAR_VALUE', "HAI has no conversion for how this rule sets ${name} ('${val.kind}').".toString())
}
Map rmActColorTemp(Map ops) {
Map got = rmActDevices(ops.devices, 'colour temperature')
if (got.ok != true) return got
if (!(ops.kelvin instanceof Number) || ((Number) ops.kelvin) < 1000 || ((Number) ops.kelvin) > 30000) {
return rmNo('RM_ACT_CT_KELVIN', "HAI takes a colour temperature from 1000 to 30000 K, and this action stores '${ops.kelvin}'.".toString())
}
List args = [ops.kelvin]
if (ops.level instanceof Number) {
if (((Number) ops.level) < 0 || ((Number) ops.level) > 100) {
return rmNo('RM_ACT_LEVEL_RANGE', "HAI takes a level from 0 to 100, and this action stores ${ops.level}.".toString())
}
args << ops.level
}
if (ops.fadeSeconds != null) {
if (!(ops.fadeSeconds instanceof Number) || ((Number) ops.fadeSeconds) < 0 || ((Number) ops.fadeSeconds) > 3600) {
return rmNo('RM_ACT_FADE_RANGE', "HAI takes a fade from 0 to 3600 seconds, and this action stores '${ops.fadeSeconds}'.".toString())
}
if (!(ops.level instanceof Number)) {
return rmNo('RM_ACT_FADE', 'This colour temperature has a fade but no level, and HAI sends the fade after the level.')
}
args << ops.fadeSeconds
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setColorTemperature', args: args]]]
}
Map rmActVolume(Map ops) {
Map got = rmActDevices(ops.devices, 'volume')
if (got.ok != true) return got
if (!(ops.level instanceof Number) || ((Number) ops.level) < 0 || ((Number) ops.level) > 100) {
return rmNo('RM_ACT_LEVEL_RANGE', "HAI takes a volume from 0 to 100, and this action stores '${ops.level}'.".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setVolume', args: [ops.level]]]]
}
Map rmActSetLevel(Map ops) {
Map got = rmActDevices(ops.devices, 'dimmer')
if (got.ok != true) return got
Object level = ops.variable != null ? [ref: (RM_HUB_VARIABLE_PREFIX + (ops.variable as String).trim()).toString()] : ops.level
if (ops.variable == null && (!(ops.level instanceof Number) || ((Number) ops.level) < 0 || ((Number) ops.level) > 100)) {
return rmNo('RM_ACT_LEVEL_RANGE', "HAI takes a level from 0 to 100, and this action stores '${ops.level}'.".toString())
}
List args = [level]
if (ops.fadeSeconds != null) {
if (!(ops.fadeSeconds instanceof Number) || ((Number) ops.fadeSeconds) < 0 || ((Number) ops.fadeSeconds) > 3600) {
return rmNo('RM_ACT_FADE_RANGE', "HAI takes a fade from 0 to 3600 seconds, and this action stores '${ops.fadeSeconds}'.".toString())
}
args << ops.fadeSeconds
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setLevel', args: args]]]
}
Map rmActAdjustLevel(Map ops) {
Map got = rmActDevices(ops.devices, 'dimmer')
if (got.ok != true) return got
if (!(ops.amount instanceof Number) || ((Number) ops.amount) < -100 || ((Number) ops.amount) > 100) {
return rmNo('RM_ACT_LEVEL_RANGE', "HAI adjusts a level by -100 to 100, and this action stores '${ops.amount}'.".toString())
}
int by = ((Number) ops.amount).intValue()
if (ops.down == true || (ops.down as String) == 'true') {
return rmNo('RM_ACT_ADJUST_FADE',
("This action adjusts the level by ${by} with fade set to true, and Rule Machine itself fails " +
"on it: it reads 'true' as a fade value, throws an error and leaves the level unchanged, so " +
'the rule does nothing there either. Turn fade off for this action in Rule Machine and scan ' +
'again.').toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'adjustLevel', args: [by]]]]
}
Map rmActPlainCommand(String method, Map ops) {
String cmd = ['getFlashSwitch': 'flash', 'getRefreshSwitch': 'refresh', 'getPollSwitch': 'poll'][method] as String
if ((ops.command as String) != cmd) {
return rmNo('RM_ACT_COMMAND', "Automation Map reports '${ops.command}' for ${method}, where HAI expects '${cmd}'.".toString())
}
Map got = rmActDevices(ops.devices, cmd)
if (got.ok != true) return got
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd]]]
}
Map rmActChime(Map ops) {
Map got = rmActDevices(ops.devices, 'chime')
if (got.ok != true) return got
if ((ops.op as String) != 'play') {
return rmNo('RM_ACT_CHIME_STOP', "This chime action stops the sound, and HAI has no chime stop to send.")
}
if (!(ops.sound instanceof Number) || ((Number) ops.sound) < 1 || ((Number) ops.sound) > 100) {
return rmNo('RM_ACT_CHIME_SOUND', "This chime action does not store a sound from 1 to 100 ('${ops.sound}').".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'playSound', args: [((Number) ops.sound).intValue()]]]]
}
Map rmActSetMode(Map ops) {
String mode = ops.mode as String
if (mode == null || mode.trim().isEmpty()) {
return rmNo('RM_ACT_MODE', ops.modeId != null ?
"This action sets mode id ${ops.modeId}, which is not one of this hub's modes.".toString() :
'This action does not say which mode to set.')
}
return [ok: true, steps: [[type: 'setMode', value: mode]]]
}
Map rmActGarage(Map ops) {
Map got = rmActDevices(ops.devices, 'garage door')
if (got.ok != true) return got
if (ops.directionConflict == true) {
return rmNo('RM_ACT_GARAGE_DIRECTION',
'Rule Machine stores two directions for this garage door that disagree, so it is not converted.')
}
String cmd = ops.command as String
if (!(cmd in ['open', 'close'])) {
return rmNo('RM_ACT_GARAGE_DIRECTION', 'This garage door action does not say whether it opens or closes.')
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd]]]
}
Map rmActDeviceCommand(Map ops, String cmd, String what) {
if ((ops.command as String) != cmd) {
return rmNo('RM_ACT_COMMAND', "Automation Map reports '${ops.command}' where HAI expects '${cmd}'.".toString())
}
Map got = rmActDevices(ops.devices, what)
if (got.ok != true) return got
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd]]]
}
Map rmActToggleLevel(Map ops) {
Map got = rmActDevices(ops.devices, 'dimmer')
if (got.ok != true) return got
if (!(ops.level instanceof Number) || ((Number) ops.level) < 1 || ((Number) ops.level) > 100) {
return rmNo('RM_ACT_LEVEL', "This toggle does not store a level from 1 to 100 ('${ops.level}').".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'toggleLevel', args: [((Number) ops.level).intValue()]]]]
}
Map rmActShadePosition(Map ops) {
Map got = rmActDevices(ops.devices, 'shade')
if (got.ok != true) return got
if (!(ops.position instanceof Number) || ((Number) ops.position) < 0 || ((Number) ops.position) > 100) {
return rmNo('RM_ACT_POSITION', "This shade action does not store a position from 0 to 100 ('${ops.position}').".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setPosition', args: [((Number) ops.position).intValue()]]]]
}
Map rmActPing(Map ops) {
String host = ops.host as String
if (host == null || host.trim().isEmpty()) return rmNo('RM_ACT_PING', 'This ping has no address.')
return [ok: true, steps: [[type: 'ping', host: host.trim()]]]
}
Map rmActFile(Map ops) {
String op = ops.op as String
String name = ops.name as String
if (!(op in ['write', 'append', 'delete'])) return rmNo('RM_ACT_FILE', "HAI does not know the file operation '${op}'.".toString())
if (name == null || name.trim().isEmpty()) return rmNo('RM_ACT_FILE', 'This file action does not name a file.')
Map step = [type: 'file', op: op, name: name.trim()]
if (op != 'delete') step.text = (ops.text ?: '') as String
return [ok: true, steps: [step]]
}
Map rmActDirected(Map ops, List allowed, String what) {
String cmd = ops.command as String
if (!(cmd in allowed)) return rmNo('RM_ACT_COMMAND', "Automation Map reports '${cmd}' for this ${what} action.".toString())
Map got = rmActDevices(ops.devices, what)
if (got.ok != true) return got
Map step = [type: 'command', refs: got.refs, command: cmd]
if (cmd == 'startLevelChange') {
if (!(ops.direction in ['up', 'down'])) return rmNo('RM_ACT_DIRECTION', 'This raise/lower action does not say which way.')
step.args = [ops.direction as String]
}
return [ok: true, steps: [step]]
}
Map rmActFanSpeed(Map ops) {
Map got = rmActDevices(ops.devices, 'fan')
if (got.ok != true) return got
String speed = ops.speed as String
if (!(speed in ['low', 'medium-low', 'medium', 'medium-high', 'high', 'on', 'off', 'auto'])) {
return rmNo('RM_ACT_FAN_SPEED', "HAI has no fan speed '${speed}'.".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setSpeed', args: [speed]]]]
}
Map rmActPushButton(Map ops) {
Map got = rmActDevices(ops.devices, 'button')
if (got.ok != true) return got
String event = (ops.event ?: 'push') as String
if (!(event in ['push', 'hold', 'doubleTap', 'release'])) {
return rmNo('RM_ACT_BUTTON_EVENT', "This action sends '${event}' to a button, which HAI does not know.".toString())
}
if (!(ops.button instanceof Number) || ((Number) ops.button) < 1 || ((Number) ops.button) > 100) {
return rmNo('RM_ACT_BUTTON_NUMBER', "This action does not store a button number from 1 to 100 ('${ops.button}').".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: event, args: [((Number) ops.button).intValue()]]]]
}
Map rmActFadeTo(Map ops) {
Map got = rmActDevices(ops.devices, 'light')
if (got.ok != true) return got
String at = ops.attribute as String
if (!(at in ['level', 'colorTemperature'])) return rmNo('RM_ACT_FADE', "HAI cannot fade '${at}'.".toString())
if (!(ops.target instanceof Number)) return rmNo('RM_ACT_FADE', 'This fade does not say what to fade to.')
if (!(ops.seconds instanceof Number) || ((Number) ops.seconds) < 1) return rmNo('RM_ACT_FADE', 'This fade does not say how long it takes.')
return [ok: true, steps: [[type: 'fade', refs: got.refs, attribute: at, to: ((Number) ops.target).intValue(),
seconds: ((Number) ops.seconds).intValue()]]]
}
Map rmActToggleColor(Map ops) {
Map got = rmActDevices(ops.devices, 'colour bulb')
if (got.ok != true) return got
if (!(ops.hue instanceof Number) || !(ops.saturation instanceof Number)) {
return rmNo('RM_ACT_COLOUR', "HAI does not know the colour '${ops.color}'.".toString())
}
List args = [ops.hue, ops.saturation]
if (ops.level instanceof Number) args << ops.level
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'toggleColor', args: args]]]
}
Map rmActToggleColorTemp(Map ops) {
Map got = rmActDevices(ops.devices, 'colour temperature bulb')
if (got.ok != true) return got
if (!(ops.kelvin instanceof Number) || ((Number) ops.kelvin) < 1000 || ((Number) ops.kelvin) > 30000) {
return rmNo('RM_ACT_COLOUR', "This toggle does not store a colour temperature from 1000 K to 30000 K ('${ops.kelvin}').".toString())
}
List args = [((Number) ops.kelvin).intValue()]
if (ops.level instanceof Number) args << ops.level
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'toggleColorTemperature', args: args]]]
}
Map rmActMusicPlayer(Map ops) {
Map got = rmActDevices(ops.devices, 'music player')
if (got.ok != true) return got
String word = (ops.action ?: '') as String
Map plain = ['play': 'play', 'pause': 'pause', 'stop': 'stop', 'mute': 'mute', 'unmute': 'unmute',
'next track': 'nextTrack', 'previous track': 'previousTrack']
plain.putAll(['toggle play/pause': 'togglePlay', 'toggle mute': 'toggleMute', 'raise volume': 'volumeUp', 'lower volume': 'volumeDown'])
if (plain.containsKey(word)) return [ok: true, steps: [[type: 'command', refs: got.refs, command: plain[word]]]]
if (word == 'play text') {
if (!(ops.text instanceof String) || ((String) ops.text).trim().isEmpty()) return rmNo('RM_ACT_COMMAND', 'This music player action says no text.')
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'playText', args: [ops.text]]]]
}
if (word in ['restore track', 'resume track']) {
if (!(ops.track instanceof String) || ((String) ops.track).trim().isEmpty()) return rmNo('RM_ACT_COMMAND', "This music player action '${word}' names no track.".toString())
return [ok: true, steps: [[type: 'command', refs: got.refs, command: word == 'restore track' ? 'restoreTrack' : 'resumeTrack', args: [ops.track]]]]
}
if (word in ['play track', 'set track']) {
if (!(ops.track instanceof String) || ((String) ops.track).trim().isEmpty()) {
return rmNo('RM_ACT_COMMAND', "This music player action '${word}' names no track.".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: word == 'play track' ? 'playTrack' : 'setTrack', args: [ops.track]]]]
}
if (word == 'set volume') {
Object vol = ops.variable != null ? [ref: (RM_HUB_VARIABLE_PREFIX + (ops.variable as String)).toString()] : ops.level
if (!(vol instanceof Map) && !(vol instanceof Number && ((Number) vol) >= 0 && ((Number) vol) <= 100)) {
return rmNo('RM_ACT_COMMAND', "This music player sets the volume to '${ops.level}'; HAI takes 0 to 100.".toString())
}
return [ok: true, steps: [[type: 'command', refs: got.refs, command: 'setVolume', args: [vol]]]]
}
return rmNo('RM_ACT_COMMAND', "HAI has no music player command for '${word}'.".toString())
}
Map rmActDeviceEnabled(Map ops) {
Map got = rmActDevices(ops.devices, 'device')
if (got.ok != true) return got
if (!(ops.enabled instanceof Boolean)) return rmNo('RM_ACT_COMMAND', 'This action does not say whether to disable or enable.')
return [ok: true, steps: [[type: 'deviceEnabled', refs: got.refs, enabled: ops.enabled]]]
}
Map rmActSiren(Map ops) {
Map got = rmActDevices(ops.devices, 'siren')
if (got.ok != true) return got
String cmd = ['siren': 'siren', 'strobe': 'strobe', 'both': 'both', 'off': 'alarmOff'][((ops.action ?: '') as String).toLowerCase()]
if (cmd == null) return rmNo('RM_ACT_COMMAND', "HAI has no siren command '${ops.action}'.".toString())
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmd]]]
}
Map rmActThermostat(Map ops) {
Map got = rmActDevices(ops.devices, 'thermostat')
if (got.ok != true) return got
Map cmds = [mode: 'setThermostatMode', fanMode: 'setThermostatFanMode', heatingSetpoint: 'setHeatingSetpoint',
coolingSetpoint: 'setCoolingSetpoint', adjustHeating: 'adjustHeatingSetpoint', adjustCooling: 'adjustCoolingSetpoint']
List present = cmds.keySet().findAll { ops[it] != null }.toList()
if (present.size() != 1) return rmNo('RM_ACT_THERMOSTAT', 'This thermostat action does not store exactly one setting.')
String k = present[0] as String
return [ok: true, steps: [[type: 'command', refs: got.refs, command: cmds[k], args: [ops[k]]]]]
}
Map rmActPerMode(String method, Map ops) {
List modes = (ops.modes instanceof List) ? ops.modes : []
if (modes.isEmpty()) return rmNo('RM_ACT_PER_MODE', 'This per-mode action lists no modes.')
Map devs = null
if (method in ['getModeSwitch', 'getDimmersPerMode', 'getColorPerMode', 'getPushButtonPerMode', 'getColorTempPerMode']) {
devs = rmActDevices(ops.devices, method == 'getModeSwitch' ? 'switch' : method == 'getPushButtonPerMode' ? 'button' : 'light')
if (devs.ok != true) return devs
}
List cases = []
for (Object mo : modes) {
Map m = mo
if (m.unreadable == true || !(m.mode instanceof String)) {
return rmNo('RM_ACT_PER_MODE', "Part of this per-mode action, for mode ${m.mode ?: m.modeId}, could not be read.".toString())
}
List then = []
switch (method) {
case 'getModeSwitch':
then << [type: 'command', refs: devs.refs, command: m.command as String]; break
case 'getChooseSwitch':
Map on = ((List) (m.on ?: [])).isEmpty() ? null : rmActDevices(m.on, 'switch')
Map off = ((List) (m.off ?: [])).isEmpty() ? null : rmActDevices(m.off, 'switch')
if (on != null && on.ok != true) return on
if (off != null && off.ok != true) return off
if (on != null) then << [type: 'command', refs: on.refs, command: 'on']
if (off != null) then << [type: 'command', refs: off.refs, command: 'off']
break
case 'getDimmersPerMode':
then << [type: 'command', refs: devs.refs, command: 'setLevel', args: [m.level]]; break
case 'getColorPerMode':
then << [type: 'command', refs: devs.refs, command: 'setColor',
args: [m.hue, m.saturation] + (m.level != null ? [m.level] : [])]; break
case 'getPushButtonPerMode':
case 'getChooseButton':
Map bd = method == 'getChooseButton' ? rmActDevices(m.devices, 'button') : devs
if (bd.ok != true) return bd
if (!(m.command in ['push', 'hold', 'doubleTap', 'release']) || !(m.button instanceof Number) ||
((Number) m.button) < 1 || ((Number) m.button) > 100) {
return rmNo('RM_ACT_BUTTON_NUMBER', "The button for mode ${m.mode} is not a number from 1 to 100 with push, hold, double tap or release.".toString())
}
then << [type: 'command', refs: bd.refs, command: m.command as String, args: [((Number) m.button).intValue()]]
break
case 'getActivateScenePerMode':
Map scd = rmActDevices(m.devices, 'scene')
if (scd.ok != true) return scd
then << [type: 'command', refs: scd.refs, command: 'on']
break
case 'getColorTempPerMode':
if (!(m.kelvin instanceof Number) || ((Number) m.kelvin) < 1000 || ((Number) m.kelvin) > 30000) {
return rmNo('RM_ACT_COLOUR', "The colour temperature for mode ${m.mode} is not from 1000 K to 30000 K.".toString())
}
then << [type: 'command', refs: devs.refs, command: 'setColorTemperature',
args: [((Number) m.kelvin).intValue()] + (m.level instanceof Number ? [m.level] : [])]
break
case 'getDelayPerMode':
if (((m.seconds ?: 0) as int) > 0) {
then << ([type: 'wait', waitKind: 'delay', seconds: m.seconds as int] + (ops.cancelable == true ? [cancelable: true] : [:]))
}
break
}
if (!then.isEmpty()) cases << [modes: [m.mode as String], then: then]
}
if (cases.isEmpty()) return rmNo('RM_ACT_PER_MODE', 'This per-mode action does nothing in any mode.')
return [ok: true, steps: [[type: 'byMode', cases: cases]]]
}
Map rmActHsm(Map ops) {
String op = ops.op as String
if (!(op in HSM_ARM_OPS)) return rmNo('RM_ACT_HSM', "HAI has no HSM command '${op}'.".toString())
return [ok: true, steps: [[type: 'hsm', op: op]]]
}
Map rmActComment(Map ops) {
return [ok: true, steps: [[type: 'comment', text: (ops.text ?: '') as String]]]
}
Map rmActHttpPost(Map ops, Map ruleCtx = null) {
String url = ops.url as String
if (url == null || url.trim().isEmpty()) return rmNo('RM_ACT_HTTP_URL', 'This HTTP request has no address.')
String power = url.contains('%') ? null : schemaHubPowerOf(url)
if (power != null && schemaHubOwnHost(schemaUrlHost(url), (Collection) ruleCtx?.hubAddresses)) {
return [ok: true, steps: [[type: power]]]
}
Map step = [type: 'http', method: ((ops.method ?: 'post') as String), url: url]
if (ops.body != null) step.body = ops.body as String
if (ops.contentType != null) step.contentType = ops.contentType as String
return [ok: true, steps: [step]]
}
Map rmActRuleControl(String kind, Map ops, Map ruleCtx = null) {
String op = ['runRuleActions': 'runActions', 'cancelRuleTimers': 'cancelTimers',
'pauseRules': 'pause', 'resumeRules': 'resume'][kind] as String
if (op == null) return rmNo('RM_ACT_RULE_OP', 'HAI does not know which rule operation this action performs.')
if (ops.self == true) {
return rmNo('RM_ACT_RULE_SELF', 'This action acts on its own rule, which HAI has no step for yet. It is left for a person.')
}
List ids = (ops.rules instanceof List) ? ops.rules : []
if (ids.isEmpty()) return rmNo('RM_ACT_RULE_TARGET', 'This action names no rule to act on.')
String engine = (ops.engine ?: '') as String
if (engine && engine != 'Rule Machine') {
return rmNo('RM_ACT_RULE_ENGINE', ("This acts on a ${engine} rule. HAI reaches Rule Machine rules only, so it would " +
'silently do nothing.').toString())
}
Map gone = rmGoneRules(ids, ruleCtx)
if (gone != null) return gone
return [ok: true, steps: [[type: 'controlRule', rules: ids.collect { ('rm:' + (it as String)).toString() }, op: op]]]
}
Map rmActWaitEvents(Map act) {
Map ops = (act.operands ?: [:])
List events = (ops.events instanceof List) ? ops.events : []
if (events.isEmpty()) {
return rmNo('RM_ACT_WAIT_EVENTS_NONE', 'This wait does not say what it is waiting for.', act.index)
}
if (ops.useDuration == true && ops.waitSeconds != null) {
return rmNo('RM_ACT_WAIT_EVENTS_DURATION',
('This wait for events also carries a duration, which HAI has not been shown the ' +
'meaning of on a wait for events.'), act.index)
}
List built = []
for (Object o : events) {
Map e = o
Map r = rmTrigger([index: e.index, capability: e.capability, operands: e])
if (r.ok != true) return r
((List) r.triggers).each { Object ev ->
if (((Map) ev).kind == 'deviceAttribute') ((Map) ev).discipline = 'event'
}
built.addAll(rmWaitAllStays((List) r.triggers))
}
Map step = [type: 'wait', waitKind: 'forEvents', events: built]
Integer secs = ops.waitSeconds == null ? null : (ops.waitSeconds as Integer)
if (secs != null && secs > 0) {
step.timeoutSeconds = secs
step.onTimeout = 'continue'
}
if (events.size() > 1 || built.size() > 1) {
step.match = 'any'
}
return [ok: true, steps: [step]]
}
List rmWaitAllStays(List evs) {
if (evs.size() < 2 || !evs.every { Object o -> o instanceof Map && ((Map) o).kind == 'duration' && ((Map) o).condition instanceof Map }) return evs
Map first = evs[0]
Map every = first.condition
if (every.match != 'all' || every.op == null || !every.containsKey('value') ||
!evs.every { Object o -> ((Map) o).condition == every && ((Map) o).seconds == first.seconds }) return evs
List refs = evs.collect { ((Map) ((Map) it).predicate).ref }
if (!(refs as Set).equals(((List) every.refs) as Set)) return evs
return [[kind: 'duration', seconds: first.seconds, predicate: new LinkedHashMap(every)]]
}
Map rmActWaitRule(Map act, Map byGroup, Map groupRefused) {
Map got = rmBranchCondition(act, byGroup, groupRefused)
if (got.ok != true) return got
Map ops = (act.operands ?: [:])
Object rawTime = ops.waitRaw != null ? ops.waitRaw : ops.timeoutRaw
if (rawTime != null) {
return rmNo('RM_ACT_WAIT_TIMEOUT', "HAI does not recognise '${rawTime}' as a wait time.".toString(), act.index)
}
Integer secs = ops.waitSeconds == null ? null : (ops.waitSeconds as Integer)
if (secs == null && ops.timeoutSeconds != null) {
return rmNo('RM_ACT_WAIT_TIME',
("This wait stores a time (${ops.timeoutSeconds} s) under the old name and does not say " +
'whether the condition must hold for it or whether it is a timeout. They do opposite ' +
'things, so it is left for a person.').toString(), act.index)
}
Map step = [type: 'wait', waitKind: 'until', predicate: got.node]
if (secs != null && secs > 0) {
if (ops.useDuration == null) {
return rmNo('RM_ACT_WAIT_TIME', ("This wait stores a time (${secs} s) without saying whether the condition " +
'must hold for it or whether it is a timeout. They do opposite things, so ' +
'it is left for a person.').toString(), act.index)
}
if (ops.useDuration != true) {
step.timeoutSeconds = secs
step.onTimeout = 'continue'
return [ok: true, steps: [step]]
}
step.staysSeconds = secs
}
return [ok: true, steps: [step]]
}
Map rmGoneRules(List ids, Map ruleCtx) {
Set known = (Set) ruleCtx?.knownRules
List gone = known == null ? [] : ids.findAll { !known.contains(it as String) }
if (gone.isEmpty()) return null
return rmNo('RM_ACT_RULE_GONE', ("This acts on rule ${gone.join(', ')}, which is no longer on the hub. Rule Machine " +
'kept the reference after the rule was deleted; remove it there, or here once copied.').toString())
}
Map rmNo(String code, String message, Object index = null) {
Map m = [ok: false, code: code, message: message]
if (index != null) m.index = index
return m
}
