#define _GNU_SOURCE
// Expat owns XML syntax, namespace expansion, attribute normalization and UTF-8.
// Unsupported inputs are replayed through ElementTree on the same descriptor.
#include <expat.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

typedef struct {
    char *bytes;
    size_t size;
    uint64_t hash, count;
} Variant;

typedef struct {
    XML_Parser parser;
    size_t depth, event_depth, trace_depth;
    uint64_t parsed, boundary;
    uint64_t events, traces, nonempty, top;
    char *name, *trace;
    size_t used, capacity;
    Variant *slots;
    size_t mask, distinct;
} Profile;

static int grow(Profile *p) {
    size_t n = p->mask + 1;
    if (n > SIZE_MAX / 2 / sizeof(Variant)) return 0;
    Variant *slots = calloc(2 * n, sizeof(Variant));
    if (!slots) return 0;
    p->mask = 2 * n - 1;
    for (size_t i = 0; i < n; ++i) {
        Variant v = p->slots[i];
        if (!v.count) continue;
        size_t j = v.hash & p->mask;
        while (slots[j].count) j = (j + 1) & p->mask;
        slots[j] = v;
    }
    free(p->slots);
    p->slots = slots;
    return 1;
}

static int record(Profile *p) {
    if (p->distinct > p->mask / 2 && !grow(p)) return 0;
    uint64_t h = UINT64_C(14695981039346656037);
    for (size_t i = 0; i < p->used; ++i)
        h = (h ^ (unsigned char)p->trace[i]) * UINT64_C(1099511628211);
    size_t i = h & p->mask;
    for (;;) {
        Variant *v = &p->slots[i];
        if (!v->count) {
            v->bytes = malloc(p->used);
            if (!v->bytes) return 0;
            memcpy(v->bytes, p->trace, p->used);
            v->hash = h;
            v->size = p->used;
            p->distinct++;
        } else if (v->hash != h || v->size != p->used ||
                   memcmp(v->bytes, p->trace, p->used)) {
            i = (i + 1) & p->mask;
            continue;
        }
        if (++v->count > p->top) p->top = v->count;
        p->nonempty++;
        p->used = 0;
        return 1;
    }
}

static int append(Profile *p, const char *value, size_t length) {
    // XML names cannot contain NUL, so including it frames each activity.
    size_t len = length + 1;
    if (len > SIZE_MAX / 2 - p->used) return 0;
    if (p->used + len > p->capacity) {
        size_t capacity = (p->used + len) * 2;
        char *buf = realloc(p->trace, capacity);
        if (!buf) return 0;
        p->trace = buf;
        p->capacity = capacity;
    }
    memcpy(p->trace + p->used, value, length);
    p->trace[p->used + length] = 0;
    p->used += len;
    return 1;
}

static void XMLCALL start(void *data, const char *tag, const char **attrs) {
    Profile *p = data;
    const char *sep = strrchr(tag, '}');
    if (sep) tag = sep + 1;
    ++p->depth;
    if (!strcmp(tag, "trace")) {
        if (p->trace_depth || p->event_depth) goto fallback;
        p->trace_depth = p->depth;
        p->traces++;
    } else if (!strcmp(tag, "event")) {
        if (p->event_depth) goto fallback;
        p->event_depth = p->depth;
        if (p->trace_depth) p->events++;
    } else if (p->trace_depth && p->depth == p->event_depth + 1 && !strcmp(tag, "string")) {
        const char *value = "";
        int concept = 0;
        for (; *attrs; attrs += 2) {
            if (!strcmp(attrs[0], "key")) concept = !strcmp(attrs[1], "concept:name");
            if (!strcmp(attrs[0], "value")) value = attrs[1];
        }
        if (concept) {
            free(p->name);
            p->name = strdup(value);
            if (!p->name) goto fallback;
        }
    }
    return;
fallback:
    XML_StopParser(p->parser, XML_FALSE);
}

static void XMLCALL end(void *data, const char *tag) {
    (void)tag;
    Profile *p = data;
    if (p->depth == p->event_depth) {
        if (p->name && *p->name && !append(p, p->name, strlen(p->name))) XML_StopParser(p->parser, XML_FALSE);
        free(p->name);
        p->name = NULL;
        p->event_depth = 0;
    } else if (p->depth == p->trace_depth) {
        if (p->used && !record(p)) XML_StopParser(p->parser, XML_FALSE);
        p->trace_depth = 0;
        if (p->depth > 1)
            p->boundary = (uint64_t)XML_GetCurrentByteIndex(p->parser) + XML_GetCurrentByteCount(p->parser);
    }
    --p->depth;
}

static void XMLCALL declaration(void *data, const char *version, const char *encoding, int standalone) {
    (void)version;
    (void)standalone;
    if (encoding && strcasecmp(encoding, "UTF-8") && strcasecmp(encoding, "US-ASCII"))
        XML_StopParser(((Profile *)data)->parser, XML_FALSE);
}

static void XMLCALL doctype(void *data, const char *name, const char *sys, const char *pub, int internal) {
    (void)name;
    (void)sys;
    (void)pub;
    (void)internal;
    XML_StopParser(((Profile *)data)->parser, XML_FALSE);
}

Profile *xes_new(void) {
    Profile *p = calloc(1, sizeof(Profile));
    if (!p) return NULL;
    p->mask = 255;
    p->slots = calloc(p->mask + 1, sizeof(Variant));
    p->parser = XML_ParserCreateNS(NULL, '}');
    if (!p->slots || !p->parser) {
        XML_ParserFree(p->parser);
        free(p->slots);
        free(p);
        return NULL;
    }
    XML_SetUserData(p->parser, p);
    XML_SetElementHandler(p->parser, start, end);
    XML_SetXmlDeclHandler(p->parser, declaration);
    XML_SetStartDoctypeDeclHandler(p->parser, doctype);
    return p;
}

// Fast path only at a parser-confirmed element boundary inside a parent.
// Accept complete, flat OpenXES traces with literal printable ASCII attributes.
// Anything else (including partial chunks) stays with Expat. No state is
// committed until we see the matching </trace>.
static const char *spaces(const char *s, const char *end) {
    while (s < end && (*s == ' ' || *s == '\r' || *s == '\n' || *s == '\t')) ++s;
    return s;
}

static const char *literal_end(const char *s, const char *end) {
    while (s < end && (unsigned char)*s - 32u < 95u &&
           *s != '"' && *s != '<' && *s != '&') ++s;
    return s;
}

#define MATCH(s, text) ((size_t)(limit - (s)) >= sizeof(text)-1 && !memcmp(s, text, sizeof(text)-1))
static const char *flat_trace(Profile *p, const char *s, const char *limit) {
    s = spaces(s, limit);
    if (!MATCH(s, "<trace>")) return NULL;
    s += 7;
    uint64_t events = 0;
    int event = 0;
    const char *name = NULL;
    size_t length = 0;
    for (;;) {
        s = spaces(s, limit);
        if (!event && MATCH(s, "</trace>")) {
            if (p->used && !record(p)) return NULL;
            p->events += events;
            ++p->traces;
            return s + 8;
        }
        if (!event && MATCH(s, "<event>")) {
            event = 1;
            ++events;
            length = 0;
            s += 7;
            continue;
        }
        if (event && MATCH(s, "</event>")) {
            if (length && !append(p, name, length)) return NULL;
            event = 0;
            s += 8;
            continue;
        }
        const char *tag = s;
        size_t width;
        if (MATCH(s, "<string ")) width = 6;
        else if (MATCH(s, "<date ")) width = 4;
        else if (MATCH(s, "<int ")) width = 3;
        else if (MATCH(s, "<float ")) width = 5;
        else if (MATCH(s, "<boolean ")) width = 7;
        else return NULL;
        s += width + 2;
        if (!MATCH(s, "key=\"")) return NULL;
        const char *key = s + 5;
        s = literal_end(key, limit);
        if (!MATCH(s, "\" value=\"")) return NULL;
        int concept = event && width == 6 && s - key == 12 && !memcmp(key, "concept:name", 12);
        const char *value = s + 9;
        s = literal_end(value, limit);
        if (concept) {
            name = value;
            length = s - value;
        }
        if (MATCH(s, "\"/>")) {
            s += 3;
        } else if (MATCH(s, "\"></") && (size_t)(limit - s) >= width + 5 &&
                   !memcmp(s + 4, tag + 1, width) && s[4 + width] == '>') {
            s += width + 5;
        } else return NULL;
    }
}
#undef MATCH

int xes_feed(Profile *p, const char *chunk, int len) {
    if (memchr(chunk, 0, len)) return 0;
    if (!len) return XML_Parse(p->parser, chunk, 0, 1) == XML_STATUS_OK;
    const char *limit = chunk + len;
    while (chunk < limit) {
        const char *close = memmem(chunk, limit - chunk, "</trace>", 8);
        const char *next = close ? close + 8 : limit;
        if (XML_Parse(p->parser, chunk, next - chunk, 0) != XML_STATUS_OK) return 0;
        p->parsed += next - chunk;
        chunk = next;
        if (p->parsed == p->boundary) {
            while ((next = flat_trace(p, chunk, limit))) chunk = next;
            p->used = 0;  // discard a speculative partial trace
        }
    }
    return 1;
}

void xes_free(Profile *p, uint64_t *result) {
    result[0] = p->events;
    result[1] = p->traces;
    result[2] = p->nonempty;
    result[3] = p->top;
    XML_ParserFree(p->parser);
    for (size_t i = 0; i <= p->mask; ++i) free(p->slots[i].bytes);
    free(p->slots);
    free(p->trace);
    free(p->name);
    free(p);
}
