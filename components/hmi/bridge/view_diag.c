/*
 * Diag pages with a diagnostic database from the SD card
 * (/db/diag/<make>.txt, docs/diag_db.md).
 *
 *   diag       database dropdown (diag_files / diag_file_sel, setting diag_db),
 *              Scan ECUs (diag_scan_text), diag_status, ECU rows built here in
 *              objects.diag_ecu_list (tap = ECU page).
 *   diag_ecu   one ECU: Identification (UDS DIDs or configured KWP local IDs),
 *              Read DTCs (19 02 FF or 18 FF, texts from the database, status
 *              decoded), Clear DTCs (14 FF FF FF after a confirmation, then read
 *              again), Save to SD (dtc_<ECU>_<date>.txt).
 *              diag_ecu_title, diag_ecu_text.
 *   diag_did   read data: database DIDs / KWP IDs of the ECU (diag_did_list /
 *              diag_did_sel), entry 0 = the field diag_did_hex: a DID (22), a KWP
 *              local ID (21) or a whole read request with spaces (diagdb_read_
 *              request_ok: 21 01, 09 02, ...). Read, Live (every 0.5 s);
 *              diag_did_result (decoded), diag_did_raw = byte table with offsets
 *              (objects.diag_did_raw_table, unscii_8, recolor: changed bytes).
 *
 * Requests go one after the other through comsm (UDS or KWP over ISO-TP on the
 * chosen car interface), only while OBD is not connected. Scan probes candidate
 * ECU addresses from the database with UDS first and then KWP if needed.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <dirent.h>
#include <sys/stat.h>
#include "esp_attr.h"
#include "esp_log.h"
#include "esp_heap_caps.h"
#include "esp_timer.h"
#include "lvgl.h"
#include "bridge.h"
#include "screens.h"
#include "settings.h"
#include "sd_card.h"
#include "comsm.h"
#include "diagdb.h"
#include "web_svc.h"

static const char *TAG = "view_diag";

#define DIAG_DIR    MOUNT_POINT "/db/diag"
#define MAX_ECU     64
#define MAX_DID     1024
#define MAX_KWP_ID  512
#define MAX_DTC     4096
#define MAX_FILES   16
#define MAX_INFO    32              /* identification DIDs per ECU */
#define INFO_LEN    96

static uivar_t v_files = UIVAR("diag_files");
static uivar_t v_file_sel = UIVAR("diag_file_sel");
static uivar_t v_scan = UIVAR("diag_scan_text");
static uivar_t v_scan_dtc = UIVAR("diag_scan_dtc_text");
static uivar_t v_status = UIVAR("diag_status");
static uivar_t v_title = UIVAR("diag_ecu_title");
static uivar_t v_text = UIVAR("diag_ecu_text");
static uivar_t v_did_title = UIVAR("diag_did_title");
static uivar_t v_did_list = UIVAR("diag_did_list");
static uivar_t v_did_sel = UIVAR("diag_did_sel");
static uivar_t v_did_hex = UIVAR("diag_did_hex");
static uivar_t v_did_live = UIVAR("diag_did_live_text");
static uivar_t v_did_result = UIVAR("diag_did_result");
static uivar_t v_did_raw = UIVAR("diag_did_raw");

typedef enum { ECU_UNKNOWN, ECU_ASKING, ECU_YES, ECU_NO, ECU_ERROR } ecu_state_t;

static diagdb_t     s_db;
static ecu_state_t *s_ecu_st;
typedef enum { ECU_PROTO_UNKNOWN, ECU_PROTO_UDS, ECU_PROTO_KWP } ecu_proto_t;
static ecu_proto_t *s_ecu_proto;
static uint8_t     *s_ecu_nrc;
static lv_obj_t   **s_row_lbl;              /* label of each ECU row */
static char         s_file[48];
static bool         s_entered, s_ecu_entered;
static int          s_sel = -1;
EXT_RAM_BSS_ATTR static char s_files[MAX_FILES * 48];
static int          s_nfiles;
static char         s_msg[128];

/* ---- one job at a time: scan, identification, DTCs, clear */
typedef enum { JOB_NONE, JOB_SCAN, JOB_INFO, JOB_DTC, JOB_CLEAR, JOB_DID } job_t;
static job_t        s_job;
static int          s_step;                 /* scan: ECU index; info: DID index */
static bool         s_sent;
static uint32_t     s_seq;
static int          s_ecu = -1;             /* ECU of the ECU page */
static bool         s_scan_dtc;             /* Scan + DTCs: also read each answering ECU's DTCs */
static int          s_scan_phase;           /* 0 tester present, 1 DTC read of the same ECU */
static int16_t     *s_ecu_ndtc;             /* per ECU: DTCs found, -1 not read */
#define ECU_DTC_LEN 1536
static char        *s_ecu_dtc;              /* per ECU: DTC text (MAX_ECU x ECU_DTC_LEN, PSRAM) */
static char         s_scan_when[32];

/* ECU page results */
static uint16_t     s_info_did[MAX_INFO];
static int          s_ninfo;
EXT_RAM_BSS_ATTR static char s_info[MAX_INFO][INFO_LEN];
EXT_RAM_BSS_ATTR static char s_dtc_text[6144];
static char         s_info_when[32], s_dtc_when[32];
static bool         s_have_info, s_have_dtc;
static char         s_job_msg[96];
EXT_RAM_BSS_ATTR static char s_page[MAX_INFO * INFO_LEN + 6144 + 512];

/* read-data page */
#define MAX_DID_LIST 128
static uint16_t     s_did_ids[MAX_DID_LIST];
static int          s_ndid_list;
EXT_RAM_BSS_ATTR static char s_did_opts[MAX_DID_LIST * 72 + 32];
static bool         s_did_entered;
static uint8_t      s_did_req[7];           /* request being read (22 DID, 1A / 21 ID, ...) */
static int          s_did_req_len;
static bool         s_live;
static int64_t      s_did_next_us;
static uint32_t     s_did_count;
EXT_RAM_BSS_ATTR static char s_did_res[192];
EXT_RAM_BSS_ATTR static char s_did_raw[5120];
/* byte table: last answer's data bytes, and which bytes changed since the request
 * was chosen (bit 0: in the last answer, bit 1: at any time) */
EXT_RAM_BSS_ATTR static uint8_t s_did_prev[COMSM_UDS_MAX];
EXT_RAM_BSS_ATTR static uint8_t s_did_moved[COMSM_UDS_MAX];
static int          s_did_prev_len = -1;
#define LIVE_PERIOD_US  500000              /* Live: one read every 0.5 s */

static void clear_results(void);
static void stamp(char *out, size_t len);

/* ---------------------------------------------------------------- database */

static bool alloc_tables(void)
{
    if (s_db.ecus) {
        return true;
    }
    s_db.ecus = heap_caps_calloc(MAX_ECU, sizeof(diagdb_ecu_t), MALLOC_CAP_SPIRAM);
    s_db.dids = heap_caps_calloc(MAX_DID, sizeof(diagdb_did_t), MALLOC_CAP_SPIRAM);
    s_db.kwp_ids = heap_caps_calloc(MAX_KWP_ID, sizeof(diagdb_kwp_id_t), MALLOC_CAP_SPIRAM);
    s_db.dtcs = heap_caps_calloc(MAX_DTC, sizeof(diagdb_dtc_t), MALLOC_CAP_SPIRAM);
    s_ecu_st = heap_caps_calloc(MAX_ECU, sizeof(ecu_state_t), MALLOC_CAP_SPIRAM);
    s_ecu_proto = heap_caps_calloc(MAX_ECU, sizeof(ecu_proto_t), MALLOC_CAP_SPIRAM);
    s_ecu_nrc = heap_caps_calloc(MAX_ECU, 1, MALLOC_CAP_SPIRAM);
    s_row_lbl = heap_caps_calloc(MAX_ECU, sizeof(lv_obj_t *), MALLOC_CAP_SPIRAM);
    s_ecu_ndtc = heap_caps_calloc(MAX_ECU, sizeof(int16_t), MALLOC_CAP_SPIRAM);
    s_ecu_dtc = heap_caps_calloc(MAX_ECU, ECU_DTC_LEN, MALLOC_CAP_SPIRAM);
    s_db.max_ecu = MAX_ECU;
    s_db.max_did = MAX_DID;
    s_db.max_kwp_id = MAX_KWP_ID;
    s_db.max_dtc = MAX_DTC;
    return s_db.ecus && s_db.dids && s_db.kwp_ids && s_db.dtcs && s_ecu_st && s_ecu_proto &&
           s_ecu_nrc && s_row_lbl && s_ecu_ndtc && s_ecu_dtc;
}

static int list_files(void)
{
    char names[MAX_FILES][48];
    int n = 0;
    DIR *d = opendir(DIAG_DIR);
    struct dirent *e;
    while (d && (e = readdir(d)) != NULL && n < MAX_FILES) {
        size_t l = strlen(e->d_name);
        if (e->d_type == DT_DIR || l < 5 || l >= sizeof(names[0]) || strcasecmp(e->d_name + l - 4, ".txt") != 0) {
            continue;
        }
        int i = n++;
        while (i > 0 && strcasecmp(names[i - 1], e->d_name) > 0) {
            strcpy(names[i], names[i - 1]);
            i--;
        }
        strcpy(names[i], e->d_name);
    }
    if (d) {
        closedir(d);
    }
    size_t o = 0;
    s_files[0] = '\0';
    for (int i = 0; i < n; i++) {
        o += snprintf(s_files + o, sizeof(s_files) - o, "%s%s", i ? "\n" : "", names[i]);
    }
    return n;
}

static bool file_at(int idx, char *out, size_t len)
{
    const char *p = s_files;
    for (int i = 0; i < idx && p; i++) {
        p = strchr(p, '\n');
        p = p ? p + 1 : NULL;
    }
    if (p == NULL || *p == '\0') {
        return false;
    }
    const char *e = strchr(p, '\n');
    size_t n = e ? (size_t)(e - p) : strlen(p);
    if (n >= len) n = len - 1;
    memcpy(out, p, n);
    out[n] = '\0';
    return true;
}

/* ---------------------------------------------------------------- ECU rows */

static void row_clicked_cb(lv_event_t *e)
{
    int i = (int)(intptr_t)lv_event_get_user_data(e);
    if (s_job == JOB_SCAN) {
        return;                         /* finish (or stop) the scan first */
    }
    s_ecu = i;
    s_ecu_entered = false;
    nav_go("diag_ecu");
}

static void build_rows(void)
{
    lv_obj_t *list = objects.diag_ecu_list;
    if (list == NULL) {
        return;
    }
    lv_obj_clean(list);
    lv_obj_set_flex_flow(list, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_style_pad_row(list, 6, LV_PART_MAIN);
    for (int i = 0; i < s_db.necu; i++) {
        lv_obj_t *b = lv_btn_create(list);
        lv_obj_set_width(b, lv_pct(100));
        lv_obj_set_height(b, 44);
        lv_obj_set_style_bg_color(b, lv_color_hex(0x22303f), LV_PART_MAIN);
        lv_obj_set_style_shadow_width(b, 0, LV_PART_MAIN);
        lv_obj_add_event_cb(b, row_clicked_cb, LV_EVENT_CLICKED, (void *)(intptr_t)i);
        lv_obj_t *l = lv_label_create(b);
        lv_obj_set_style_text_font(l, &lv_font_montserrat_16, LV_PART_MAIN);
        lv_obj_align(l, LV_ALIGN_LEFT_MID, 4, 0);
        lv_label_set_text(l, "");
        s_row_lbl[i] = l;
    }
    if (s_db.necu == 0) {
        lv_obj_t *l = lv_label_create(list);
        lv_obj_set_width(l, lv_pct(100));
        lv_label_set_long_mode(l, LV_LABEL_LONG_WRAP);
        lv_obj_set_style_text_font(l, &lv_font_montserrat_16, LV_PART_MAIN);
        lv_label_set_text(l, "Upload a database file (docs/diag_db.md) on the web page into db/diag/; "
                             "sd/db/diag/generic.txt in the project is a starting point.");
    }
}

static void update_rows(void)
{
    for (int i = 0; i < s_db.necu; i++) {
        if (s_row_lbl[i] == NULL) {
            continue;
        }
        const diagdb_ecu_t *e = &s_db.ecus[i];
        const char *st = s_ecu_st[i] == ECU_ASKING ? "asking..." : s_ecu_st[i] == ECU_YES ? "answers"
                       : s_ecu_st[i] == ECU_NO ? "no answer" : s_ecu_st[i] == ECU_ERROR ? "link error" : "";
        char t[140], d[40] = "", p[16] = "";
        if (s_ecu_st[i] == ECU_YES) {
            snprintf(p, sizeof(p), " (%s)", s_ecu_proto[i] == ECU_PROTO_KWP ? "KWP" :
                     s_ecu_proto[i] == ECU_PROTO_UDS ? "UDS" : "protocol?");
        }
        if (s_ecu_st[i] == ECU_YES && s_ecu_ndtc[i] > 0) {
            snprintf(d, sizeof(d), ", %d DTC%s", s_ecu_ndtc[i], s_ecu_ndtc[i] == 1 ? "" : "s");
        } else if (s_ecu_st[i] == ECU_YES && s_ecu_ndtc[i] == 0) {
            snprintf(d, sizeof(d), ", no DTCs");
        } else if (s_ecu_st[i] == ECU_YES && s_ecu_dtc[i * ECU_DTC_LEN]) {
            snprintf(d, sizeof(d), ", DTCs: %.24s", s_ecu_dtc + i * ECU_DTC_LEN);
        } else if (s_job == JOB_SCAN && s_scan_phase == 2 && s_step == i) {
            snprintf(d, sizeof(d), ", reading DTCs...");
        }
        if (s_ecu_st[i] == ECU_YES && s_ecu_nrc[i]) {
            snprintf(t, sizeof(t), "%-20s  %03X / %03X   %s%s (negative answer %02X)%s", e->name, e->tx, e->rx, st, p,
                     s_ecu_nrc[i], d);
        } else {
            snprintf(t, sizeof(t), "%-20s  %03X / %03X   %s%s%s", e->name, e->tx, e->rx, st, p, d);
        }
        if (strcmp(lv_label_get_text(s_row_lbl[i]), t) != 0) {
            lv_label_set_text(s_row_lbl[i], t);
        }
    }
}

static void load(const char *name)
{
    s_job = JOB_NONE;
    s_db.necu = s_db.ndid = s_db.nkwp_id = s_db.ndtc = 0;
    memset(s_row_lbl, 0, MAX_ECU * sizeof(lv_obj_t *));
    strlcpy(s_file, name, sizeof(s_file));
    char path[96];
    snprintf(path, sizeof(path), DIAG_DIR "/%s", name);
    FILE *f = fopen(path, "r");
    if (f == NULL) {
        snprintf(s_msg, sizeof(s_msg), "cannot open %.40s", name);
        build_rows();
        return;
    }
    bool ok = diagdb_parse(&s_db, f);
    fclose(f);
    clear_results();
    if (!ok) {
        snprintf(s_msg, sizeof(s_msg), "%.24s: no ECUs%s%.60s", name, s_db.error[0] ? " - " : "", s_db.error);
    } else if (s_db.skipped) {
        snprintf(s_msg, sizeof(s_msg), "%lu lines skipped, first: %.60s", (unsigned long)s_db.skipped, s_db.error);
    } else {
        s_msg[0] = '\0';
    }
    build_rows();
    ESP_LOGI(TAG, "%s: %u ECUs, %u DIDs, %u KWP IDs, %u DTC texts, %lu lines skipped", name, s_db.necu,
             s_db.ndid, s_db.nkwp_id, s_db.ndtc, (unsigned long)s_db.skipped);
}

static void enter(void)
{
    if (!alloc_tables()) {
        snprintf(s_msg, sizeof(s_msg), "out of memory");
        return;
    }
    s_nfiles = waveshare_sd_card_mounted() ? list_files() : 0;
    uv_str(&v_files, s_nfiles ? s_files : "(no .txt files in db/diag/)");
    app_settings_t c;
    settings_get(&c);
    int sel = 0;
    char name[48];
    for (int i = 0; i < s_nfiles && file_at(i, name, sizeof(name)); i++) {
        if (strcmp(name, c.diag_db) == 0) {
            sel = i;
        }
    }
    s_sel = sel;
    uv_int(&v_file_sel, sel);
    if (s_nfiles && file_at(sel, name, sizeof(name))) {
        if (strcmp(name, s_file) != 0) {
            load(name);
        }
    } else if (s_file[0] == '\0') {
        build_rows();
    }
}

/* ---------------------------------------------------------------- jobs */

static bool obd_idle(const char *what)
{
    comsm_status_t cs;
    comsm_get_status(&cs);
    if (cs.state != COMSM_IDLE) {
        char t[112];
        snprintf(t, sizeof(t), "Disconnect OBD first (OBD page): %s uses the same link.", what);
        view_show_message("Diag", t);
        return false;
    }
    return true;
}

static void start_job(job_t j)
{
    s_job = j;
    s_step = 0;
    s_sent = false;
}

static bool ecu_uses_kwp(int ecu)
{
    if (s_ecu_proto[ecu] == ECU_PROTO_KWP) return true;
    return s_ecu_proto[ecu] == ECU_PROTO_UNKNOWN && s_db.ecus[ecu].protocol == DIAGDB_PROTOCOL_KWP;
}

static void clear_results(void)
{
    memset(s_ecu_st, 0, MAX_ECU * sizeof(ecu_state_t));
    memset(s_ecu_proto, 0, MAX_ECU * sizeof(ecu_proto_t));
    for (int i = 0; i < MAX_ECU; i++) {
        s_ecu_ndtc[i] = -1;
        s_ecu_dtc[i * ECU_DTC_LEN] = '\0';
    }
}

static void scan_start(bool dtcs)
{
    if (s_job == JOB_SCAN) {
        s_job = JOB_NONE;                       /* Stop */
        return;
    }
    if (s_job != JOB_NONE || !obd_idle("the scan")) {
        return;
    }
    if (s_db.necu == 0) {
        view_show_message("Diag", "No database loaded: upload one (e.g. generic.txt) on the web page into db/diag/.");
        return;
    }
    clear_results();
    s_scan_dtc = dtcs;
    s_scan_phase = 0;
    stamp(s_scan_when, sizeof(s_scan_when));
    start_job(JOB_SCAN);
}

void view_diag_scan(void)
{
    scan_start(false);
}

void view_diag_scan_dtc(void)
{
    scan_start(true);
}

static void stamp(char *out, size_t len)
{
    time_t t = time(NULL);
    if (t > 1700000000) {
        struct tm tm;
        localtime_r(&t, &tm);
        strftime(out, len, "%Y-%m-%d %H:%M:%S", &tm);
    } else {
        snprintf(out, len, "clock not set");
    }
}

void view_diag_read_info(void)
{
    if (s_job != JOB_NONE || s_ecu < 0 || !obd_idle("diagnostics")) {
        return;
    }
    bool kwp = ecu_uses_kwp(s_ecu);
    s_ninfo = 0;
    if (kwp) {
        for (int i = 0; i < s_db.nkwp_id && s_ninfo < MAX_INFO; i++) {
            const diagdb_kwp_id_t *d = &s_db.kwp_ids[i];
            if (d->ecu != s_ecu && d->ecu != DIAGDB_ALL) continue;
            bool dup = false;
            for (int k = 0; k < s_ninfo; k++) dup |= s_info_did[k] == d->local_id;
            if (!dup) {
                s_info_did[s_ninfo] = d->local_id;
                snprintf(s_info[s_ninfo], INFO_LEN, "%.60s: ...",
                         diagdb_find_kwp_id(&s_db, s_ecu, d->local_id)->name);
                s_ninfo++;
            }
        }
    } else {
        for (int i = 0; i < s_db.ndid && s_ninfo < MAX_INFO; i++) {
            const diagdb_did_t *d = &s_db.dids[i];
            if (d->did < 0xF180 || d->did > 0xF1FF || (d->ecu != s_ecu && d->ecu != DIAGDB_ALL)) {
                continue;
            }
            bool dup = false;
            for (int k = 0; k < s_ninfo; k++) dup |= s_info_did[k] == d->did;
            if (!dup) {
                s_info_did[s_ninfo] = d->did;
                snprintf(s_info[s_ninfo], INFO_LEN, "%.60s: ...", diagdb_find_did(&s_db, s_ecu, d->did)->name);
                s_ninfo++;
            }
        }
    }
    if (s_ninfo == 0) {
        view_show_message("Identification", kwp
                          ? "The database has no [kwp_id] entries for this ECU."
                          : "The database has no identification DIDs (F180..F1FF) for this ECU.");
        return;
    }
    s_have_info = true;
    stamp(s_info_when, sizeof(s_info_when));
    s_job_msg[0] = '\0';
    start_job(JOB_INFO);
}

void view_diag_read_dtc(void)
{
    if (s_job != JOB_NONE || s_ecu < 0 || !obd_idle("diagnostics")) {
        return;
    }
    strcpy(s_dtc_text, "reading...");
    s_have_dtc = true;
    s_job_msg[0] = '\0';
    start_job(JOB_DTC);
}

static void clear_confirm_cb(lv_event_t *e)
{
    lv_obj_t *mbox = lv_event_get_current_target(e);
    const char *btn = lv_msgbox_get_active_btn_text(mbox);
    if (btn && strcmp(btn, "Clear") == 0 && s_job == JOB_NONE && s_ecu >= 0 && obd_idle("diagnostics")) {
        ESP_LOGI(TAG, "user confirmed DTC clear on %s", s_db.ecus[s_ecu].name);
        strcpy(s_dtc_text, "clearing...");
        s_have_dtc = true;
        start_job(JOB_CLEAR);
    }
    lv_msgbox_close_async(mbox);
}

void view_diag_clear_dtc(void)
{
    if (s_job != JOB_NONE || s_ecu < 0) {
        return;
    }
    static const char *btns[] = { "Clear", "Cancel", "" };
    char t[160];
    snprintf(t, sizeof(t), "Erase the trouble codes and their freeze frames in %s?\n\n"
             "Use with ignition on and engine off.", s_db.ecus[s_ecu].name);
    lv_obj_t *mbox = lv_msgbox_create(NULL, "Clear trouble codes?", t, btns, false);
    lv_obj_set_style_text_font(mbox, &lv_font_montserrat_20, LV_PART_MAIN);
    lv_obj_set_width(mbox, 520);
    lv_obj_add_event_cb(mbox, clear_confirm_cb, LV_EVENT_VALUE_CHANGED, NULL);
    lv_obj_center(mbox);
}

static const char *nrc_text(uint8_t nrc)
{
    switch (nrc) {
    case 0x10: return "general reject";
    case 0x11: return "service not supported";
    case 0x12: return "sub-function not supported";
    case 0x13: return "wrong length";
    case 0x22: return "conditions not correct";
    case 0x31: return "not supported";
    case 0x33: return "security access denied";
    case 0x7E: return "not in this session";
    case 0x7F: return "service not in this session";
    default:   return "negative answer";
    }
}

/* the status bits that matter to a reader */
static void status_text(uint8_t st, char *out, size_t len)
{
    size_t o = 0;
    out[0] = '\0';
    if (st & 0x01) o += snprintf(out + o, len - o, "%sfailed now", o ? ", " : "");
    if (st & 0x08) o += snprintf(out + o, len - o, "%sconfirmed", o ? ", " : "");
    if (st & 0x04) o += snprintf(out + o, len - o, "%spending", o ? ", " : "");
    if (st & 0x80) o += snprintf(out + o, len - o, "%sMIL on", o ? ", " : "");
    if (o == 0) {
        snprintf(out, len, "stored");
    }
}

/* 19 02 answer of `ecu` -> text; returns the number of DTCs, -1 if not read */
static int format_dtcs(const comsm_uds_result_t *r, int ecu, char *out, size_t len)
{
    size_t o = 0;
    if (r->state == COMSM_UDS_NEGATIVE) {
        snprintf(out, len, "%s (NRC %02X)", nrc_text(r->nrc), r->nrc);
        return -1;
    }
    if (r->state != COMSM_UDS_DONE || r->len < 3 || r->data[0] != 0x59) {
        if (r->state == COMSM_UDS_TIMEOUT) {
            snprintf(out, len, "no answer");
        } else {
            snprintf(out, len, "error %s", r->error);
        }
        return -1;
    }
    int n = (r->len - 3) / 4;
    if (n == 0) {
        snprintf(out, len, "no trouble codes");
        return 0;
    }
    o += snprintf(out + o, len - o, "%d trouble code%s:", n, n == 1 ? "" : "s");
    for (int i = 0; i < n && o + 180 < len; i++) {
        const uint8_t *p = r->data + 3 + 4 * i;
        uint32_t code = (uint32_t)p[0] << 16 | (uint32_t)p[1] << 8 | p[2];
        char c[12], st[64];
        diagdb_format_dtc(code, c);
        status_text(p[3], st, sizeof(st));
        const char *t = diagdb_dtc_text(&s_db, ecu, code);
        o += snprintf(out + o, len - o, "\n  %s  %.64s\n      status %02X: %s",
                      c, t ? t : "(no text in the database)", p[3], st);
    }
    return n;
}

static int format_kwp_dtcs(const comsm_uds_result_t *r, int ecu, char *out, size_t len)
{
    if (r->state == COMSM_UDS_NEGATIVE) {
        snprintf(out, len, "KWP DTC request refused (NRC %02X)", r->nrc);
        return -1;
    }
    if (r->state != COMSM_UDS_DONE || r->len < 2 || r->data[0] != 0x58) {
        snprintf(out, len, "%s", r->state == COMSM_UDS_TIMEOUT ? "no answer to KWP DTC request" : "invalid KWP DTC response");
        return -1;
    }
    size_t off = 2;                     /* 58 + numberOfDTC */
    if (r->data[1] > (r->len - off) / 3 || r->len != off + 3u * r->data[1]) {
        snprintf(out, len, "malformed KWP DTC response (%u bytes)", r->len);
        return -1;
    }
    int n = r->data[1];
    if (n == 0) {
        snprintf(out, len, "no trouble codes");
        return 0;
    }
    size_t o = (size_t)snprintf(out, len, "%d trouble code%s:", n, n == 1 ? "" : "s");
    for (int i = 0; i < n && o + 120 < len; i++) {
        const uint8_t *p = r->data + off + 3 * i;
        uint32_t code = ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8);
        char c[8];
        snprintf(c, sizeof(c), "%02X%02X", p[0], p[1]);
        const char *text = diagdb_dtc_text(&s_db, ecu, code);
        o += snprintf(out + o, len - o, "\n  %s  %.64s\n      KWP status %02X",
                      c, text ? text : "(no text in the database)", p[2]);
    }
    return n;
}

static void dtc_result(const comsm_uds_result_t *r)
{
    stamp(s_dtc_when, sizeof(s_dtc_when));
    if (ecu_uses_kwp(s_ecu)) {
        format_kwp_dtcs(r, s_ecu, s_dtc_text, sizeof(s_dtc_text));
    } else {
        format_dtcs(r, s_ecu, s_dtc_text, sizeof(s_dtc_text));
    }
}

/* Response bytes before the data: positive SID + the echoed identifier. */
static int did_header(void)
{
    switch (s_did_req[0]) {
    case 0x22: return 3;
    case 0x21: case 0x1A: case 0x09: return 2;
    default:   return 1;
    }
}

static void did_req_text(char *out, size_t len)
{
    size_t o = 0;
    out[0] = '\0';
    for (int i = 0; i < s_did_req_len && o + 4 < len; i++) {
        o += snprintf(out + o, len - o, "%s%02X", i ? " " : "", s_did_req[i]);
    }
}

/* Data bytes as a table of 16 per row with offsets; bytes changed in this answer
 * amber, bytes that changed before cyan (label recolor, objects.diag_did_raw_table). */
static size_t did_table(const uint8_t *p, int n, char *out, size_t len)
{
    bool same = s_did_prev_len == n;
    size_t o = snprintf(out, len, "    ");
    for (int c = 0; c < 16 && c < n; c++) {
        o += snprintf(out + o, len - o, " %02X", c);
    }
    for (int i = 0; i < n && o + 40 < len; i++) {
        if (i % 16 == 0) {
            o += snprintf(out + o, len - o, "\n%02X: ", i);
        }
        uint8_t m = s_did_moved[i] & 2;
        if (same && p[i] != s_did_prev[i]) {
            m = 3;
        }
        s_did_moved[i] = m;
        const char *col = (m & 1) ? "FFB000" : m ? "40C0FF" : NULL;
        o += col ? snprintf(out + o, len - o, " #%s %02X#", col, p[i])
                 : snprintf(out + o, len - o, " %02X", p[i]);
    }
    if (!same) {
        memset(s_did_moved + n, 0, sizeof(s_did_moved) - n);
    }
    memcpy(s_did_prev, p, n);
    s_did_prev_len = n;
    return o;
}

static void did_result(const comsm_uds_result_t *r)
{
    char when[32], rq[24];
    stamp(when, sizeof(when));
    did_req_text(rq, sizeof(rq));
    s_did_count++;
    int hdr = did_header();
    bool valid = r->state == COMSM_UDS_DONE && r->len >= hdr && r->data[0] == (uint8_t)(s_did_req[0] + 0x40) &&
                 memcmp(r->data + 1, s_did_req + 1, hdr - 1) == 0;
    /* identifiers from the database are decoded */
    const diagdb_did_t *d = NULL;
    const diagdb_kwp_id_t *kd = NULL;
    if (s_did_req[0] == 0x22 && s_did_req_len == 3) {
        d = diagdb_find_did(&s_db, s_ecu, (uint16_t)(s_did_req[1] << 8 | s_did_req[2]));
    } else if (s_did_req[0] == 0x1A) {
        kd = diagdb_find_kwp_id(&s_db, s_ecu, s_did_req[1]);
    }
    if (valid) {
        const uint8_t *p = r->data + hdr;
        int n = r->len - hdr;
        char v[96];
        if (d) {
            diagdb_decode(d, p, n, v, sizeof(v));
            snprintf(s_did_res, sizeof(s_did_res), "%s  %.48s:  %s", rq, d->name, v);
        } else if (kd) {
            diagdb_did_t value = { .type = kd->type, .scale = kd->scale, .offset = kd->offset };
            strlcpy(value.unit, kd->unit, sizeof(value.unit));
            diagdb_decode(&value, p, n, v, sizeof(v));
            snprintf(s_did_res, sizeof(s_did_res), "%s  %.48s:  %s", rq, kd->name, v);
        } else {
            snprintf(s_did_res, sizeof(s_did_res), "%s: %d data bytes%s", rq, n,
                     s_did_req[0] == 0x22 || s_did_req[0] == 0x1A ? " (not in the database)" : "");
        }
        size_t o = did_table(p, n, s_did_raw, sizeof(s_did_raw));
        bool text = n > 0;
        for (int i = 0; i < n; i++) {
            text &= (p[i] >= 0x20 && p[i] < 0x7F) || p[i] == 0 || p[i] == 0xFF;
        }
        if (text && o + n + 16 < sizeof(s_did_raw)) {
            o += snprintf(s_did_raw + o, sizeof(s_did_raw) - o, "\ntext: \"");
            for (int i = 0; i < n; i++) {
                /* '#' would start a recolor */
                s_did_raw[o++] = (p[i] >= 0x20 && p[i] < 0x7F && p[i] != '#') ? (char)p[i] : '.';
            }
            o += snprintf(s_did_raw + o, sizeof(s_did_raw) - o, "\"");
        }
        snprintf(s_did_raw + o, sizeof(s_did_raw) - o, "\n%s, read %lu time%s%s", when,
                 (unsigned long)s_did_count, s_did_count == 1 ? "" : "s",
                 s_did_count > 1 ? "  (#FFB000 amber# = just changed, #40C0FF cyan# = changed before)" : "");
    } else {
        if (r->state == COMSM_UDS_NEGATIVE) {
            snprintf(s_did_res, sizeof(s_did_res), "%s: %s (NRC %02X)", rq, nrc_text(r->nrc), r->nrc);
        } else if (r->state == COMSM_UDS_TIMEOUT) {
            snprintf(s_did_res, sizeof(s_did_res), "%s: no answer", rq);
        } else if (r->state == COMSM_UDS_DONE) {
            snprintf(s_did_res, sizeof(s_did_res), "%s: unexpected answer (%u bytes, starts %02X)", rq, r->len,
                     r->len ? r->data[0] : 0);
        } else {
            snprintf(s_did_res, sizeof(s_did_res), "%s: error %s", rq, r->error);
        }
        snprintf(s_did_raw, sizeof(s_did_raw), "%s, read %lu time%s", when, (unsigned long)s_did_count,
                 s_did_count == 1 ? "" : "s");
    }
}

/* Runs the current job one request at a time. */
static void job_step(void)
{
    if (s_job == JOB_NONE) {
        return;
    }
    if ((s_job == JOB_SCAN && s_step >= s_db.necu) || (s_job == JOB_INFO && s_step >= s_ninfo)) {
        s_job = JOB_NONE;
        return;
    }
    comsm_uds_result_t r;
    comsm_uds_get(&r);
    int ecu = s_job == JOB_SCAN ? s_step : s_ecu;
    if (!s_sent) {
        uint8_t req[7];
        uint8_t len = 0;
        switch (s_job) {
        case JOB_SCAN:
            if (s_scan_phase == 0 && s_db.ecus[ecu].protocol == DIAGDB_PROTOCOL_KWP) {
                s_scan_phase = 1;
            }
            if (s_scan_phase == 0) {
                req[0] = 0x3E; req[1] = 0x00; len = 2;
            } else if (s_scan_phase == 1) {
                req[0] = 0x10; req[1] = 0x81; len = 2;
            } else {
                if (ecu_uses_kwp(ecu)) {
                    memcpy(req, s_db.ecus[ecu].kwp_dtc_req, s_db.ecus[ecu].kwp_dtc_len);
                    len = s_db.ecus[ecu].kwp_dtc_len;
                } else {
                    req[0] = 0x19; req[1] = 0x02; req[2] = 0xFF; len = 3;
                }
            }
            break;
        case JOB_INFO:
            if (ecu_uses_kwp(ecu)) {
                req[0] = 0x1A; req[1] = (uint8_t)s_info_did[s_step]; len = 2;
            } else {
                req[0] = 0x22; req[1] = s_info_did[s_step] >> 8; req[2] = s_info_did[s_step] & 0xFF; len = 3;
            }
            break;
        case JOB_DTC:
            if (ecu_uses_kwp(ecu)) {
                memcpy(req, s_db.ecus[ecu].kwp_dtc_req, s_db.ecus[ecu].kwp_dtc_len);
                len = s_db.ecus[ecu].kwp_dtc_len;
            } else {
                req[0] = 0x19; req[1] = 0x02; req[2] = 0xFF; len = 3;
            }
            break;
        case JOB_CLEAR:
            req[0] = 0x14;
            if (ecu_uses_kwp(ecu)) {
                req[1] = 0xFF; req[2] = 0x00; len = 3;
            } else {
                req[1] = 0xFF; req[2] = 0xFF; req[3] = 0xFF; len = 4;
            }
            break;
        case JOB_DID:
            memcpy(req, s_did_req, s_did_req_len);
            len = s_did_req_len;
            break;
        default: return;
        }
        if (comsm_uds_request(s_db.ecus[ecu].tx, s_db.ecus[ecu].rx, req, len) == ESP_OK) {
            s_sent = true;
            s_seq = r.seq;
            if (s_job == JOB_SCAN && s_ecu_st[ecu] == ECU_UNKNOWN) {
                s_ecu_st[ecu] = ECU_ASKING;
            }
        } else {
            comsm_status_t cs;
            comsm_get_status(&cs);
            if (cs.state != COMSM_IDLE) {
                s_job = JOB_NONE;               /* OBD connected meanwhile */
                snprintf(s_job_msg, sizeof(s_job_msg), "stopped: OBD connected");
            }
        }
        return;
    }
    if (r.seq == s_seq || r.state == COMSM_UDS_BUSY) {
        return;                                 /* still waiting */
    }
    s_sent = false;
    if (r.state == COMSM_UDS_ERROR) {
        snprintf(s_job_msg, sizeof(s_job_msg), "link: %s", r.error[0] ? r.error : "error");
    }
    switch (s_job) {
    case JOB_SCAN:
        if (s_scan_phase == 2) {                /* DTCs of an answering ECU */
            int n = ecu_uses_kwp(ecu)
                    ? format_kwp_dtcs(&r, ecu, s_ecu_dtc + ecu * ECU_DTC_LEN, ECU_DTC_LEN)
                    : format_dtcs(&r, ecu, s_ecu_dtc + ecu * ECU_DTC_LEN, ECU_DTC_LEN);
            s_ecu_ndtc[ecu] = (int16_t)n;
            s_scan_phase = 0;
            s_step++;
            break;
        }
        if (s_scan_phase == 0 && r.state == COMSM_UDS_TIMEOUT) {
            s_scan_phase = 1;                   /* try KWP session start on the same IDs */
            break;
        }
        if (s_scan_phase == 0) {
            bool uds_answer = r.state == COMSM_UDS_DONE || r.state == COMSM_UDS_NEGATIVE;
            if (uds_answer) {
                s_ecu_st[ecu] = ECU_YES;
                s_ecu_proto[ecu] = ECU_PROTO_UDS;
                s_ecu_nrc[ecu] = r.state == COMSM_UDS_NEGATIVE ? r.nrc : 0;
                s_scan_phase = 1;           /* disambiguate KWP even if Tester Present answered */
                break;
            }
            s_scan_phase = 1;               /* try KWP session start on the same IDs */
            break;
        }
        bool was_present = s_ecu_st[ecu] == ECU_YES;
        bool got_response = r.state == COMSM_UDS_DONE || r.state == COMSM_UDS_NEGATIVE;
        bool kwp_session = r.state == COMSM_UDS_DONE && r.len >= 2 &&
                           r.data[0] == 0x50 && r.data[1] == 0x81;
        bool uds_default = r.state == COMSM_UDS_DONE && r.len >= 2 &&
                           r.data[0] == 0x50 && (r.data[1] & 0x7F) == 0x01;
        bool configured_kwp = s_db.ecus[ecu].protocol == DIAGDB_PROTOCOL_KWP;
        if (kwp_session || (!was_present && configured_kwp && got_response)) {
            s_ecu_st[ecu] = ECU_YES;
            s_ecu_proto[ecu] = ECU_PROTO_KWP;
            s_ecu_nrc[ecu] = r.state == COMSM_UDS_NEGATIVE ? r.nrc : 0;
        } else if (!was_present && uds_default) {
            s_ecu_st[ecu] = ECU_YES;
            s_ecu_proto[ecu] = ECU_PROTO_UDS;
            s_ecu_nrc[ecu] = 0;
        } else if (!was_present && got_response) {
            s_ecu_st[ecu] = ECU_YES;
            s_ecu_proto[ecu] = ECU_PROTO_UNKNOWN;
            s_ecu_nrc[ecu] = r.state == COMSM_UDS_NEGATIVE ? r.nrc : 0;
        } else if (!was_present) {
            s_ecu_st[ecu] = r.state == COMSM_UDS_ERROR ? ECU_ERROR : ECU_NO;
            s_ecu_nrc[ecu] = 0;
        }
        if (s_scan_dtc && s_ecu_st[ecu] == ECU_YES) s_scan_phase = 2;
        else { s_scan_phase = 0; s_step++; }
        break;
    case JOB_INFO: {
        char v[72];
        if (ecu_uses_kwp(s_ecu)) {
            const diagdb_kwp_id_t *d = diagdb_find_kwp_id(&s_db, s_ecu, (uint8_t)s_info_did[s_step]);
            if (r.state == COMSM_UDS_DONE && r.len >= 2 && r.data[0] == 0x5A &&
                r.data[1] == (uint8_t)s_info_did[s_step] && d) {
                diagdb_did_t value = { .type = d->type, .scale = d->scale, .offset = d->offset };
                strlcpy(value.unit, d->unit, sizeof(value.unit));
                diagdb_decode(&value, r.data + 2, r.len - 2, v, sizeof(v));
            } else if (r.state == COMSM_UDS_NEGATIVE) {
                snprintf(v, sizeof(v), "(%s)", nrc_text(r.nrc));
            } else {
                snprintf(v, sizeof(v), "%s", r.state == COMSM_UDS_TIMEOUT ? "(no answer)" : "(error)");
            }
            snprintf(s_info[s_step], INFO_LEN, "%02X %.34s: %.50s", (uint8_t)s_info_did[s_step],
                     d ? d->name : "KWP ID", v);
        } else if (r.state == COMSM_UDS_NEGATIVE) {
            const diagdb_did_t *d = diagdb_find_did(&s_db, s_ecu, s_info_did[s_step]);
            snprintf(v, sizeof(v), "(%s)", nrc_text(r.nrc));
            snprintf(s_info[s_step], INFO_LEN, "%.40s: %.50s", d ? d->name : "?", v);
        } else {
            const diagdb_did_t *d = diagdb_find_did(&s_db, s_ecu, s_info_did[s_step]);
            if (r.state == COMSM_UDS_DONE && r.len >= 3 && r.data[0] == 0x62 &&
                (r.data[1] << 8 | r.data[2]) == s_info_did[s_step] && d) {
                diagdb_decode(d, r.data + 3, r.len - 3, v, sizeof(v));
            } else {
                snprintf(v, sizeof(v), r.state == COMSM_UDS_TIMEOUT ? "(no answer)" : "(error)");
            }
            snprintf(s_info[s_step], INFO_LEN, "%.40s: %.50s", d ? d->name : "?", v);
        }
        s_step++;
        break;
    }
    case JOB_DTC:
        dtc_result(&r);
        s_job = JOB_NONE;
        break;
    case JOB_DID:
        did_result(&r);
        s_job = JOB_NONE;
        break;
    case JOB_CLEAR:
        if (r.state == COMSM_UDS_DONE) {
            ESP_LOGI(TAG, "DTCs cleared in %s", s_db.ecus[s_ecu].name);
            strcpy(s_dtc_text, "cleared, reading again...");
            start_job(JOB_DTC);
        } else {
            snprintf(s_dtc_text, sizeof(s_dtc_text), "clear failed: %s",
                     r.state == COMSM_UDS_NEGATIVE ? nrc_text(r.nrc) : r.state == COMSM_UDS_TIMEOUT ? "no answer" : "error");
            s_job = JOB_NONE;
        }
        break;
    default:
        s_job = JOB_NONE;
        break;
    }
}

/* ---------------------------------------------------------------- ECU page */

static void build_page(void)
{
    size_t o = 0;
    o += snprintf(s_page + o, sizeof(s_page) - o, "IDENTIFICATION");
    if (s_have_info) {
        o += snprintf(s_page + o, sizeof(s_page) - o, "  (%s)", s_info_when);
        for (int i = 0; i < s_ninfo; i++) {
            o += snprintf(s_page + o, sizeof(s_page) - o, "\n  %s", s_info[i]);
        }
    } else {
        o += snprintf(s_page + o, sizeof(s_page) - o, "\n  press Identification");
    }
    o += snprintf(s_page + o, sizeof(s_page) - o, "\n\nTROUBLE CODES");
    if (s_have_dtc) {
        o += snprintf(s_page + o, sizeof(s_page) - o, "  (%s)\n  %s", s_dtc_when, s_dtc_text);
    } else {
        o += snprintf(s_page + o, sizeof(s_page) - o, "\n  press Read DTCs");
    }
    if (s_job_msg[0]) {
        snprintf(s_page + o, sizeof(s_page) - o, "\n\n%s", s_job_msg);
    }
}

void view_diag_save(void)
{
    if (s_ecu < 0 || (!s_have_info && !s_have_dtc)) {
        view_show_message("Save", "Read the identification or the trouble codes first.");
        return;
    }
    char name[24], st[20] = "", path[96];
    strlcpy(name, s_db.ecus[s_ecu].name, sizeof(name));
    for (char *p = name; *p; p++) {
        if (!((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') || (*p >= '0' && *p <= '9'))) *p = '-';
    }
    time_t t = time(NULL);
    if (t > 1700000000) {
        struct tm tm;
        localtime_r(&t, &tm);
        strftime(st, sizeof(st), "%Y%m%d_%H%M%S", &tm);
    } else {
        snprintf(st, sizeof(st), "%lu", (unsigned long)(esp_log_timestamp() / 1000));
    }
    snprintf(path, sizeof(path), MOUNT_POINT "/dtc_%s_%s.txt", name, st);
    FILE *f = fopen(path, "w");
    if (f == NULL) {
        view_show_message("Save failed", "Could not write to the SD card.");
        return;
    }
    build_page();
    fprintf(f, "OBD_Dash diagnostics report\nECU: %s (request %03X, answer %03X)\nDatabase: %s\n\n%s\n",
            s_db.ecus[s_ecu].name, s_db.ecus[s_ecu].tx, s_db.ecus[s_ecu].rx, s_file, s_page);
    fclose(f);
    char m[112];
    snprintf(m, sizeof(m), "Saved to %.90s", path);
    view_show_message("Saved", m);
    ESP_LOGI(TAG, "%s", m);
}

void view_diag_save_report(void)
{
    bool any = false;
    for (int i = 0; i < s_db.necu; i++) {
        any |= s_ecu_st[i] != ECU_UNKNOWN;
    }
    if (!any || s_job == JOB_SCAN) {
        view_show_message("Save report", s_job == JOB_SCAN ? "Wait for the scan to finish." : "Scan first (Scan + DTCs for the trouble codes).");
        return;
    }
    char st[20] = "", path[80];
    time_t t = time(NULL);
    if (t > 1700000000) {
        struct tm tm;
        localtime_r(&t, &tm);
        strftime(st, sizeof(st), "%Y%m%d_%H%M%S", &tm);
    } else {
        snprintf(st, sizeof(st), "%lu", (unsigned long)(esp_log_timestamp() / 1000));
    }
    snprintf(path, sizeof(path), MOUNT_POINT "/dtc_scan_%s.txt", st);
    FILE *f = fopen(path, "w");
    if (f == NULL) {
        view_show_message("Save failed", "Could not write to the SD card.");
        return;
    }
    int yes = 0, with_dtc = 0;
    for (int i = 0; i < s_db.necu; i++) {
        yes += s_ecu_st[i] == ECU_YES;
        with_dtc += s_ecu_ndtc[i] > 0;
    }
    fprintf(f, "OBD_Dash scan report\nScan: %s\nDatabase: %s\n%d of %u ECUs answered, %d with trouble codes\n",
            s_scan_when, s_file, yes, s_db.necu, with_dtc);
    for (int i = 0; i < s_db.necu; i++) {
        const diagdb_ecu_t *e = &s_db.ecus[i];
        const char *state = s_ecu_st[i] == ECU_YES ? "answers" : s_ecu_st[i] == ECU_NO ? "no answer"
                          : s_ecu_st[i] == ECU_ERROR ? "link error" : "not asked";
        const char *proto = s_ecu_proto[i] == ECU_PROTO_KWP ? "KWP" :
                            s_ecu_proto[i] == ECU_PROTO_UDS ? "UDS" : "unknown protocol";
        fprintf(f, "\n%s (request %03X, answer %03X, %s): %s\n", e->name, e->tx, e->rx, proto, state);
        if (s_ecu_st[i] == ECU_YES) {
            fprintf(f, "  %s\n", s_ecu_dtc[i * ECU_DTC_LEN] ? s_ecu_dtc + i * ECU_DTC_LEN : "trouble codes not read");
        }
    }
    fclose(f);
    char m[112];
    snprintf(m, sizeof(m), "Saved to %.90s", path);
    view_show_message("Saved", m);
    ESP_LOGI(TAG, "%s", m);
}

static void update_ecu_page(void)
{
    if (s_ecu < 0 || s_ecu >= s_db.necu) {
        uv_str(&v_title, "no ECU");
        uv_str(&v_text, "");
        return;
    }
    if (!s_ecu_entered) {
        s_ecu_entered = true;
        s_have_info = s_have_dtc = false;
        s_job_msg[0] = '\0';
    }
    const diagdb_ecu_t *e = &s_db.ecus[s_ecu];
    const char *proto = s_ecu_proto[s_ecu] == ECU_PROTO_KWP ? "KWP" :
                        s_ecu_proto[s_ecu] == ECU_PROTO_UDS ? "UDS" : "unscanned";
    uv_strf(&v_title, "%s  (%03X / %03X)  %s%s", e->name, e->tx, e->rx, proto,
            s_job != JOB_NONE ? "  - working..." : "");
    build_page();
    uv_str(&v_text, s_page);
}

/* ---------------------------------------------------------------- read-data page */

static void did_enter(void)
{
    s_ndid_list = 0;
    bool kwp = ecu_uses_kwp(s_ecu);
    size_t o = snprintf(s_did_opts, sizeof(s_did_opts), kwp
                        ? "(field: local ID for 21, or request ->)" : "(field: DID, or request ->)");
    if (kwp) {
        for (int i = 0; i < s_db.nkwp_id && s_ndid_list < MAX_DID_LIST; i++) {
            const diagdb_kwp_id_t *d = &s_db.kwp_ids[i];
            if (d->ecu != s_ecu && d->ecu != DIAGDB_ALL) continue;
            bool dup = false;
            for (int k = 0; k < s_ndid_list; k++) dup |= s_did_ids[k] == d->local_id;
            if (dup) continue;
            const diagdb_kwp_id_t *best = diagdb_find_kwp_id(&s_db, s_ecu, d->local_id);
            s_did_ids[s_ndid_list++] = d->local_id;
            o += snprintf(s_did_opts + o, sizeof(s_did_opts) - o, "\n%02X  %.60s", d->local_id, best->name);
        }
    } else {
        for (int i = 0; i < s_db.ndid && s_ndid_list < MAX_DID_LIST; i++) {
            const diagdb_did_t *d = &s_db.dids[i];
            if (d->ecu != s_ecu && d->ecu != DIAGDB_ALL) continue;
            bool dup = false;
            for (int k = 0; k < s_ndid_list; k++) dup |= s_did_ids[k] == d->did;
            if (dup) continue;
            const diagdb_did_t *best = diagdb_find_did(&s_db, s_ecu, d->did);
            s_did_ids[s_ndid_list++] = d->did;
            o += snprintf(s_did_opts + o, sizeof(s_did_opts) - o, "\n%04X  %.60s", d->did, best->name);
        }
    }
    uv_str(&v_did_list, s_did_opts);
    uv_int(&v_did_sel, s_ndid_list ? 1 : 0);
    s_live = false;
    s_did_count = 0;
    s_did_req_len = 0;
    s_did_prev_len = -1;
    s_did_res[0] = s_did_raw[0] = '\0';
}

/* Request chosen on the page -> req / len; false (and a message) if none.
 * List entry: 22 DID (UDS) or 1A local ID (KWP). Field: 4 hex digits = 22 DID
 * (UDS ECU), 2 hex digits = 21 local ID (KWP ECU, ReadDataByLocalIdentifier),
 * with spaces = a whole read request (21 01, 1A 90, 09 02, 22 01 00). */
static bool chosen_request(uint8_t *req, int *len)
{
    bool kwp = ecu_uses_kwp(s_ecu);
    int sel = uv_get_int(&v_did_sel, 0);
    if (sel >= 1 && sel <= s_ndid_list) {
        uint16_t id = s_did_ids[sel - 1];
        if (kwp) {
            req[0] = 0x1A; req[1] = (uint8_t)id; *len = 2;
        } else {
            req[0] = 0x22; req[1] = id >> 8; req[2] = id & 0xFF; *len = 3;
        }
        return true;
    }
    char t[24];
    uv_get_str(&v_did_hex, t, sizeof(t));
    bool spaced = strchr(t, ' ') != NULL;
    int digits = 0, n = 0;
    bool ok = true;
    uint8_t b[16];
    for (const char *c = t; *c && ok; c++) {
        if (*c == ' ') {
            ok = digits % 2 == 0;           /* no half bytes: "2 101" */
            continue;
        }
        char h[2] = { *c, 0 };
        char *e;
        unsigned v = (unsigned)strtoul(h, &e, 16);
        ok = *e == '\0' && n < (int)sizeof(b);
        if (ok) {
            if (digits % 2 == 0) b[n++] = (uint8_t)(v << 4); else b[n - 1] |= (uint8_t)v;
            digits++;
        }
    }
    ok &= digits % 2 == 0 && n > 0;
    if (ok && !spaced) {
        if (!kwp && n == 2) {
            req[0] = 0x22; req[1] = b[0]; req[2] = b[1]; *len = 3;
            return true;
        }
        if (kwp && n == 1) {
            req[0] = 0x21; req[1] = b[0]; *len = 2;
            return true;
        }
        ok = false;
    }
    if (ok && n <= 7 && diagdb_read_request_ok(b, n)) {
        memcpy(req, b, n);
        *len = n;
        return true;
    }
    view_show_message("Read data", ok
                      ? "Only read requests: 22 (UDS), 21 / 1A (KWP), 09 / 01 (OBD), up to 7 bytes."
                      : kwp ? "Choose a KWP ID, type a local ID (01 = 21 01), or a whole request with spaces "
                              "(1A 90, 09 02)."
                            : "Choose a DID, type 4 hex digits (F190 = 22 F1 90), or a whole request with "
                              "spaces (09 02).");
    return false;
}

static void did_start(void)
{
    uint8_t req[7];
    int len;
    if (s_ecu < 0 || !chosen_request(req, &len)) {
        s_live = false;
        return;
    }
    if (len != s_did_req_len || memcmp(req, s_did_req, len) != 0) {
        s_did_count = 0;                    /* other request: new byte table */
        s_did_prev_len = -1;
        memset(s_did_moved, 0, sizeof(s_did_moved));
    }
    memcpy(s_did_req, req, len);
    s_did_req_len = len;
    start_job(JOB_DID);
}

void view_diag_did_read(void)
{
    if (s_job != JOB_NONE || !obd_idle("diagnostics")) {
        return;
    }
    s_live = false;
    did_start();
}

void view_diag_did_live(void)
{
    if (s_live) {
        s_live = false;
        return;
    }
    if (!obd_idle("diagnostics")) {
        return;
    }
    s_live = true;
    s_did_next_us = 0;
    s_did_prev_len = -1;                    /* the change marks start with this run */
    memset(s_did_moved, 0, sizeof(s_did_moved));
}

static void update_did_page(void)
{
    if (s_ecu < 0 || s_ecu >= s_db.necu) {
        uv_str(&v_did_title, "no ECU");
        return;
    }
    if (!s_did_entered) {
        s_did_entered = true;
        did_enter();
    }
    int64_t now = esp_timer_get_time();
    if (s_live && s_job == JOB_NONE && now >= s_did_next_us) {
        s_did_next_us = now + LIVE_PERIOD_US;
        did_start();
    }
    const diagdb_ecu_t *e = &s_db.ecus[s_ecu];
    uv_strf(&v_did_title, "%s  (%03X / %03X) - %s%s", e->name, e->tx, e->rx,
            ecu_uses_kwp(s_ecu) ? "KWP: list = 1A ID, field 01 = 21 01" : "UDS: 22 DID",
            s_job == JOB_DID ? "  - reading..." : "");
    uv_str(&v_did_live, s_live ? "Stop live" : "Live");
    uv_str(&v_did_result, s_did_res[0] ? s_did_res : "Choose an entry or type an ID / request, then Read (or Live: every 0.5 s).");
    uv_str(&v_did_raw, s_did_raw);
}

/* ---------------------------------------------------------------- 250 ms */

void view_diag_update(bool visible)
{
    bool ecu_page = nav_is("diag_ecu");
    bool did_page = nav_is("diag_did");
    if (!did_page) {
        s_did_entered = false;
        s_live = false;
    }
    if (!visible && !ecu_page && !did_page) {
        s_entered = false;
        s_job = JOB_NONE;
        return;
    }
    job_step();
    if (did_page) {
        update_did_page();
        return;
    }
    if (ecu_page) {
        update_ecu_page();
        return;
    }
    if (!s_entered) {
        s_entered = true;
        enter();
    }
    int sel = uv_get_int(&v_file_sel, s_sel);
    if (sel != s_sel && sel >= 0 && sel < s_nfiles && s_job == JOB_NONE) {
        s_sel = sel;
        char name[48];
        if (file_at(sel, name, sizeof(name))) {
            load(name);
            app_settings_t c;
            settings_get(&c);
            strlcpy(c.diag_db, name, sizeof(c.diag_db));
            settings_put(&c);
        }
    }
    uv_str(&v_scan, s_job == JOB_SCAN && !s_scan_dtc ? "Stop" : "Scan ECUs");
    uv_str(&v_scan_dtc, s_job == JOB_SCAN && s_scan_dtc ? "Stop" : "Scan + DTCs");
    int yes = 0, asked = 0;
    for (int i = 0; i < s_db.necu; i++) {
        yes += s_ecu_st[i] == ECU_YES;
        asked += s_ecu_st[i] == ECU_YES || s_ecu_st[i] == ECU_NO || s_ecu_st[i] == ECU_ERROR;
    }
    comsm_status_t cs;
    comsm_get_status(&cs);
    if (cs.session_open && s_msg[0] == '\0') {
        snprintf(s_msg, sizeof(s_msg), "Session %02X open on %03X (tester present every 2 s).",
                 cs.session_type, cs.session_tx);
    } else if (!cs.session_open && strncmp(s_msg, "Session ", 8) == 0) {
        s_msg[0] = '\0';
    }
    if (s_db.necu == 0) {
        uv_strf(&v_status, "%s", s_msg[0] ? s_msg : "no database loaded");
    } else {
        uv_strf(&v_status, "%s: %u ECUs, %u DIDs, %u DTC texts. %s%d of %d answered. Tap an ECU for details. "
                "PC tool PIN %s.%s%s",
                s_file, s_db.necu, s_db.ndid, s_db.ndtc, s_job == JOB_SCAN ? "Scanning... " : "", yes, asked,
                web_svc_pin(), s_msg[0] ? "  " : "", s_msg);
    }
    update_rows();
}
