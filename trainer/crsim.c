/*
 * crsim.c (v2) - a Clash Royale simulator plus a small neural policy, written to train the bot on any computer
 * (Google Colab / Kaggle from a phone browser).
 *
 * v2 replaces the rough 5 Hz model with a 20 Hz engine that follows the game's rules much more closely:
 *   - real per-card numbers from game_data.json (hit points, damage, hit speed, FIRST HIT delay, speed, range,
 *     sight, collision radius, mass, deploy time, shields, spawners, death spawns) and the real level scaling by rarity
 *   - bodies: ground units collide and push each other by mass, towers/buildings are obstacles, the river can only
 *     be crossed on the two bridges (hogs jump it), flying units live in their own layer
 *   - targeting: nearest target in sight, buildings-only units, lock-on while attacking, lane towers by default
 *   - attacks: load time, hit speed, projectiles that fly (and miss when the target dies), splash, stun, knockback,
 *     charge, kamikaze, death damage, death spawns, reflect (Electro Giant), spawners (Witch, Hut, Tombstone ...)
 *   - spells: flight delay, waves (Arrows), crown-tower damage percentage, Lightning's three targets, Zap stun,
 *     Log/Barrel rolling with knockback, Tornado pull, Poison damage over time, Graveyard, Goblin Barrel
 *   - rules: elixir timeline from the game files, tower king activation, pocket placement after a princess tower
 *     falls, overtime, crowns, tie-break by the weakest tower
 * The input features of the neural network are unchanged, so policy.json files stay compatible with the app.
 *
 * Build:  gcc -O3 -march=native -shared -fPIC -o libcrsim.so crsim.c -lm
 */
#include <math.h>
#include <string.h>
#include <stdint.h>
#include <stdlib.h>

#define NU 160
#define NC 200
#define MAXE 480
#define MAXP 320
#define MAXF 96
#define SF 149
#define AF 20
#define F_IN (SF + AF)
#define H 24
#define NPARAM (F_IN * H + H + H + 1 + SF + 1)
#define US 40
#define CS 40
#define DT 0.05f
#define VERSION 2

/* ---- field order of one unit / one card in the blob (data_pack.py mirrors this exactly) ---- */
enum {
    U_HP, U_DMG, U_HS, U_FH, U_SPD, U_RNG, U_SIGHT, U_RAD, U_MASS, U_AREA, U_LIFE, U_DEPLOY, U_SHIELD,
    U_FLY, U_BLD, U_AIR, U_GND, U_ONLYB, U_SPN, U_SPU, U_SPINT, U_SPFIRST, U_DSN, U_DSU, U_DDMG, U_DDRAD,
    U_PROJ, U_STUN, U_KB, U_JUMP, U_KAMI, U_CHD, U_CHSPD, U_CHDMG, U_REFL, U_VALUE, U_SPNEED, U_PIERCE, U_SPARE1, U_SPARE2
};
enum {
    C_COST, C_TYPE, C_SPDMG, C_SPR, C_TPCT, C_MAXT, C_NSUM, C_SU0, C_SU1, C_SU2, C_SU3, C_SN0, C_SN1, C_SN2, C_SN3,
    C_F0, C_F1, C_F2, C_F3, C_F4, C_F5, C_F6, C_F7, C_LM, C_WAVES, C_WGAP, C_DELAY, C_STUN, C_KB, C_PULL, C_DUR,
    C_DOT, C_LINE, C_SPAWNOVER, C_GNDONLY, C_LINESPD, C_FREEZE, C_SPARE1, C_SPARE2, C_SPARE3
};

typedef struct {
    int nu, nc;
    float U[NU][US];
    float C[NC][CS];
    /* names the policy code below uses */
    int cost[NC], type[NC];
    float spDmg[NC], spR[NC], cardF[NC][8];
} Data;
static Data D;

/* global settings (cr_set_cfg) */
static struct {
    float towerHp, towerDmg;     /* tower level multiplier versus the level-1 numbers of game_data.json */
    float startElixir;
    float jitter;                /* +- share applied to every card's strength per game and side (domain randomisation) */
    float speedJit;              /* +- share applied to unit speeds per game */
    float tpr;                   /* tower projectile speed */
    float tiebreak;              /* 1: lowest-hp tower loses a tied overtime, 0: draw */
} CFG = {2.18f, 2.18f, 5.f, 0.f, 0.f, 13.f, 1.f};

/* optional trace of the plays of one game (debugging): t, side, card, tx, ty */
static float TR[400][5]; static int TRN = 0, TRON = 0;

typedef struct {
    int side, u, tower, princess, dead, id;
    int fly, bld, air, gnd, onlyB, jump, kami;
    int tgt, inr;
    float x, y, hp, maxhp, shield, dmg, lm, rad, mass, sight, rng, hs, fh, spd, value, area;
    float cd, deployT, lifeT, spawnT, stunT, kbx, kby, kbT, run, spInt, ddmg, ddrad, projSpd, stunHit, kbHit, reflect;
    float chd, chspd, chdmg;
    int charged, spN, spU, dsN, dsU, spNeed, hasLife, firstSpawn;
    float jitSpd;
} E;

typedef struct {   /* a flying shot */
    int act, side, tid, fly_ok, gnd_ok, kami;
    float x, y, tx, ty, speed, dmg, area, stun, kb, tpct;
} P;

typedef struct {   /* a spell that is on its way / active */
    int act, side, c, wdone, nhit, hit[64], spU, spN, lineSpawned;
    float x, y, t, delay, waves, wgap, dmg, tpct, R, stun, kb, pull, dur, dot, line, spawnOver, linespd, dirY, lm, spawnT, dotT;
    int maxT, gndOnly;
} F;

#define MEM_CARD_FEATURES 128
typedef struct { float t, x; int cost, type, card; } HistPlay;

typedef struct {
    E w[MAXE];
    P pr[MAXP];
    F fx[MAXF];
    int n, nextId;
    float elixir[2];
    int hand[2][4], queue[2][4];
    int kingAct[2];
    float t, jit[2];
    float waste[2];   /* elixir thrown away by sitting at 10 */
    uint64_t rs;
    HistPlay history[2][32];
    int history_n[2];
} G;

static float WASTE_PEN = 1.0f;
static int WASTE_INIT = 0;
static inline uint64_t rnd(G *g) {
    g->rs ^= g->rs << 13; g->rs ^= g->rs >> 7; g->rs ^= g->rs << 17;
    return g->rs;
}
static inline float rndf(G *g) { return (float)((rnd(g) >> 11) * (1.0 / 9007199254740992.0)); }

int cr_nparam(void) { return NPARAM; }
int cr_nfeat(void) { return F_IN; }
int cr_version(void) { return VERSION; }
int cr_unit_stride(void) { return US; }
int cr_card_stride(void) { return CS; }

void cr_set_cfg(const double *c, int n) {
    if (n > 0) CFG.towerHp = (float)c[0];
    if (n > 1) CFG.towerDmg = (float)c[1];
    if (n > 2) CFG.startElixir = (float)c[2];
    if (n > 3) CFG.jitter = (float)c[3];
    if (n > 4) CFG.speedJit = (float)c[4];
    if (n > 5) CFG.tpr = (float)c[5];
    if (n > 6) CFG.tiebreak = (float)c[6];
}

/* blob: [nu, nc, US, CS, units (US each), cards (CS each)] as doubles */
int cr_load(const double *b, int len) {
    if (len < 4) return 1;
    int nu = (int)b[0], nc = (int)b[1];
    if (nu > NU || nc > NC) return 2;
    if ((int)b[2] != US || (int)b[3] != CS) return 4;
    if (len != 4 + nu * US + nc * CS) return 3;
    memset(&D, 0, sizeof(D));
    D.nu = nu; D.nc = nc;
    const double *p = b + 4;
    for (int i = 0; i < nu; i++) for (int k = 0; k < US; k++) D.U[i][k] = (float)*p++;
    for (int i = 0; i < nc; i++) {
        for (int k = 0; k < CS; k++) D.C[i][k] = (float)*p++;
        D.cost[i] = (int)D.C[i][C_COST]; D.type[i] = (int)D.C[i][C_TYPE];
        D.spDmg[i] = D.C[i][C_SPDMG]; D.spR[i] = D.C[i][C_SPR];
        for (int k = 0; k < 8; k++) D.cardF[i][k] = D.C[i][C_F0 + k];
    }
    return 0;
}

/* ---------------------------------------------------------------- the arena */

#define RIVER_LO 15.f
#define RIVER_HI 17.f
static const float BRIDGE_X[2] = {3.5f, 14.5f};
static const float BRIDGE_HALF = 1.5f;

static inline float dist2(float ax, float ay, float bx, float by) { float dx = ax - bx, dy = ay - by; return dx * dx + dy * dy; }
static inline float distf(float ax, float ay, float bx, float by) { return sqrtf(dist2(ax, ay, bx, by)); }
static inline int is_static(const E *e) { return e->tower || e->bld; }

static E *add_tower(G *g, int side, float x, float y, int princess) {
    E *e = &g->w[g->n++];
    memset(e, 0, sizeof(E));
    e->side = side; e->u = -1; e->tower = 1; e->princess = princess; e->id = ++g->nextId;
    e->x = x; e->y = y;
    e->hp = e->maxhp = (princess ? 1400.f : 2400.f) * CFG.towerHp;
    e->dmg = 50.f * CFG.towerDmg;
    e->rng = princess ? 7.5f : 7.0f;
    e->sight = e->rng;
    e->hs = princess ? 0.8f : 1.0f;
    e->fh = 0.4f;
    e->rad = princess ? 1.5f : 2.0f;
    e->mass = 1e6f;
    e->air = e->gnd = 1;
    e->projSpd = CFG.tpr;
    e->lm = 1.f;
    return e;
}

static E *add_unit(G *g, int side, int u, float x, float y, float deploy, float lm) {
    if (g->n >= MAXE) return NULL;
    const float *d = D.U[u];
    E *e = &g->w[g->n++];
    memset(e, 0, sizeof(E));
    e->side = side; e->u = u; e->id = ++g->nextId;
    if (x < 0.3f) x = 0.3f; if (x > 17.7f) x = 17.7f; if (y < 0.3f) y = 0.3f; if (y > 31.7f) y = 31.7f;
    e->x = x; e->y = y;
    e->lm = lm;
    e->hp = e->maxhp = d[U_HP] * lm;
    e->shield = d[U_SHIELD] * lm;
    e->dmg = d[U_DMG] * lm;
    e->hs = d[U_HS] > 0.05f ? d[U_HS] : 1.f;
    e->fh = d[U_FH];
    e->jitSpd = 1.f + (rndf(g) - 0.5f) * 2.f * CFG.speedJit;
    e->spd = d[U_SPD] * e->jitSpd;
    e->rng = d[U_RNG]; e->sight = d[U_SIGHT]; e->rad = d[U_RAD] > 0.05f ? d[U_RAD] : 0.5f; e->mass = d[U_MASS] > 0.f ? d[U_MASS] : 6.f;
    e->area = d[U_AREA];
    e->fly = (int)d[U_FLY]; e->bld = (int)d[U_BLD]; e->air = (int)d[U_AIR]; e->gnd = (int)d[U_GND]; e->onlyB = (int)d[U_ONLYB];
    e->jump = (int)d[U_JUMP]; e->kami = (int)d[U_KAMI];
    e->deployT = deploy > 0.f ? deploy : d[U_DEPLOY];
    e->hasLife = d[U_LIFE] > 0.f; e->lifeT = d[U_LIFE];
    e->spN = (int)d[U_SPN]; e->spU = (int)d[U_SPU]; e->spInt = d[U_SPINT]; e->spNeed = (int)d[U_SPNEED];
    e->spawnT = d[U_SPFIRST] > 0.f ? d[U_SPFIRST] : d[U_SPINT];
    e->dsN = (int)d[U_DSN]; e->dsU = (int)d[U_DSU]; e->ddmg = d[U_DDMG] * lm; e->ddrad = d[U_DDRAD];
    e->projSpd = d[U_PROJ]; e->stunHit = d[U_STUN]; e->kbHit = d[U_KB];
    e->chd = d[U_CHD]; e->chspd = d[U_CHSPD]; e->chdmg = d[U_CHDMG];
    e->reflect = d[U_REFL] * lm;
    e->value = d[U_VALUE];
    e->cd = e->fh;
    return e;
}

static E *byid(G *g, int id, int hint) {
    if (hint >= 0 && hint < g->n && g->w[hint].id == id) return &g->w[hint];
    for (int i = 0; i < g->n; i++) if (g->w[i].id == id) return &g->w[i];
    return NULL;
}

static inline int can_hit(const E *a, const E *t) {
    return t->fly ? a->air : a->gnd;
}

/* ---------------------------------------------------------------- damage, death */

static void spawn_group(G *g, int side, int u, int n, float cx, float cy, float deploy, float lm, int spread);
static void die(G *g, E *e);

static void stun(E *t, float secs) {
    if (t->tower || t->bld || secs <= 0.f) return;
    if (t->stunT < secs) t->stunT = secs;
    t->inr = 0; t->charged = 0; t->run = 0.f;
}

static void knock(E *t, float fromX, float fromY, float dist) {
    if (t->tower || t->bld || dist <= 0.f) return;
    float dx = t->x - fromX, dy = t->y - fromY, d = sqrtf(dx * dx + dy * dy);
    if (d < 0.05f) { dx = 0.f; dy = t->side == 0 ? -1.f : 1.f; d = 1.f; }
    t->kbx = dx / d * dist / 0.25f; t->kby = dy / d * dist / 0.25f; t->kbT = 0.25f;
    t->inr = 0; t->charged = 0; t->run = 0.f;
}

static void hurt(G *g, E *t, float dmg) {
    if (t->dead || dmg <= 0.f) return;
    if (t->shield > 0.f) {
        if (t->shield >= dmg) { t->shield -= dmg; return; }
        dmg -= t->shield; t->shield = 0.f;
    }
    t->hp -= dmg;
    if (t->tower && !t->princess) g->kingAct[t->side] = 1;
    if (t->hp <= 0.f) die(g, t);
}

/* damage to everything an attack/explosion reaches around (x,y) */
static void splash(G *g, int side, float x, float y, float r, float dmg, int airOk, int gndOk, float stunS, float kbD, float towerPct, int ignoreId) {
    int n0 = g->n;
    for (int i = 0; i < n0; i++) {
        E *o = &g->w[i];
        if (o->dead || o->side == side) continue;
        if (o->fly ? !airOk : !gndOk) continue;
        if (distf(x, y, o->x, o->y) - o->rad > r) continue;
        float d = dmg;
        if (o->tower && towerPct >= 0.f) d = dmg * towerPct / 100.f;
        (void)ignoreId;
        if (stunS > 0.f) stun(o, stunS);
        if (kbD > 0.f) knock(o, x, y, kbD);
        hurt(g, o, d);
    }
}

static void die(G *g, E *e) {
    if (e->dead) return;
    e->dead = 1; e->hp = 0.f;
    if (e->tower) return;
    if (e->ddmg > 0.f) splash(g, e->side, e->x, e->y, e->ddrad > 0.f ? e->ddrad : 3.f, e->ddmg, 1, 1, 0.f, 0.f, -1.f, 0);
    if (e->dsN > 0 && e->dsU >= 0) spawn_group(g, e->side, e->dsU, e->dsN, e->x, e->y, 0.3f, e->lm, 1);
}

/* formation of n units around a point */
static void spawn_group(G *g, int side, int u, int n, float cx, float cy, float deploy, float lm, int spread) {
    float rad = D.U[u][U_RAD] > 0.05f ? D.U[u][U_RAD] : 0.5f;
    float sp = 2.f * rad + 0.2f;
    for (int i = 0; i < n; i++) {
        float dx = 0.f, dy = 0.f;
        if (n == 2) { dx = (i - 0.5f) * sp; }
        else if (n == 3) { static const float ox[3] = {0.f, -0.5f, 0.5f}, oy[3] = {-0.55f, 0.35f, 0.35f}; dx = ox[i] * sp * 1.1f; dy = oy[i] * sp * 1.1f; }
        else if (n >= 4) {
            float R = sp * n / 6.283f * 1.25f; if (R < sp) R = sp;
            float a = 6.283f * i / n;
            dx = cosf(a) * R; dy = sinf(a) * R;
        }
        if (spread == 2) { dx += (rndf(g) - 0.5f) * 1.2f; dy += (rndf(g) - 0.5f) * 1.2f; }
        add_unit(g, side, u, cx + dx, cy + dy, deploy, lm);
    }
}

/* ---------------------------------------------------------------- shots */

static void shoot(G *g, E *a, E *t, float dmg) {
    float sp = a->projSpd;
    if (sp <= 0.f) {   /* melee (or instant): damage now */
        if (a->area > 0.f) splash(g, a->side, t->x, t->y, a->area, dmg, a->air, a->gnd, a->stunHit, a->kbHit, -1.f, 0);
        else {
            if (a->stunHit > 0.f) stun(t, a->stunHit);
            if (a->kbHit > 0.f) knock(t, a->x, a->y, a->kbHit);
            hurt(g, t, dmg);
        }
        /* Electro Giant style reflection: melee attackers are zapped */
        if (t->reflect > 0.f && !a->tower && a->rng <= 2.5f && !a->dead) { stun(a, 0.5f); hurt(g, a, t->reflect); }
        return;
    }
    for (int i = 0; i < MAXP; i++) {
        P *p = &g->pr[i];
        if (p->act) continue;
        memset(p, 0, sizeof(P));
        p->act = 1; p->side = a->side; p->tid = t->id; p->x = a->x; p->y = a->y; p->tx = t->x; p->ty = t->y;
        p->speed = sp; p->dmg = dmg; p->area = a->area; p->stun = a->stunHit; p->kb = a->kbHit;
        p->fly_ok = a->air; p->gnd_ok = a->gnd; p->tpct = -1.f;
        return;
    }
}

static void step_projectiles(G *g) {
    for (int i = 0; i < MAXP; i++) {
        P *p = &g->pr[i];
        if (!p->act) continue;
        E *t = byid(g, p->tid, -1);
        if (t && !t->dead) { p->tx = t->x; p->ty = t->y; }
        float d = distf(p->x, p->y, p->tx, p->ty);
        float step = p->speed * DT;
        if (d <= step + (t ? t->rad * 0.5f : 0.f)) {
            p->act = 0;
            if (p->area > 0.f) splash(g, p->side, p->tx, p->ty, p->area, p->dmg, p->fly_ok, p->gnd_ok, p->stun, p->kb, -1.f, 0);
            else if (t && !t->dead) { if (p->stun > 0.f) stun(t, p->stun); if (p->kb > 0.f) knock(t, p->x, p->y, p->kb); hurt(g, t, p->dmg); }
        } else {
            p->x += (p->tx - p->x) / d * step; p->y += (p->ty - p->y) / d * step;
        }
    }
}

/* ---------------------------------------------------------------- behaviour of one unit */

static E *default_tower(G *g, const E *e) {
    E *best = NULL; float bd = 1e9f;
    int left = e->x < 9.f;
    for (int j = 0; j < g->n; j++) {
        E *o = &g->w[j];
        if (!o->tower || o->side == e->side || o->dead) continue;
        float pen = 0.f;
        if (o->princess) { if ((o->x < 9.f) != left) pen = 7.f; }
        else {
            /* the king is the goal of a lane only after its princess tower has fallen */
            int laneDead = 0;
            for (int k = 0; k < g->n; k++) { E *q = &g->w[k]; if (q->tower && q->princess && q->side == o->side && ((q->x < 9.f) == left) && q->dead) laneDead = 1; }
            pen = laneDead ? 0.f : 9.f;
        }
        float d = distf(e->x, e->y, o->x, o->y) + pen;
        if (d < bd) { bd = d; best = o; }
    }
    return best;
}

static E *acquire(G *g, E *e) {
    E *best = NULL; float bd = 1e9f;
    for (int j = 0; j < g->n; j++) {
        E *o = &g->w[j];
        if (o->dead || o->side == e->side || o->hp <= 0.f) continue;
        if (!can_hit(e, o)) continue;
        if (e->onlyB && !o->bld && !o->tower) continue;
        float d = distf(e->x, e->y, o->x, o->y) - o->rad;
        if (d <= e->sight && d < bd) { bd = d; best = o; }
    }
    if (best) return best;
    if (e->tower) return NULL;
    if (e->bld) return NULL;
    return default_tower(g, e);
}

static inline int in_range(const E *e, const E *o) {
    return distf(e->x, e->y, o->x, o->y) - o->rad - e->rad <= e->rng + 0.05f;
}

static void walk(G *g, E *e, float tx, float ty, float spd) {
    float gx = tx, gy = ty;
    if (!e->fly && !e->jump) {
        int cur = e->y < RIVER_LO ? 0 : (e->y > RIVER_HI ? 1 : 2);
        int tb = ty < 16.f ? 0 : 1;
        if (cur == 2) {
            float bx = fabsf(e->x - BRIDGE_X[0]) < fabsf(e->x - BRIDGE_X[1]) ? BRIDGE_X[0] : BRIDGE_X[1];
            gx = bx; gy = tb == 0 ? RIVER_LO - 0.6f : RIVER_HI + 0.6f;
        } else if (cur != tb) {
            float c0 = fabsf(e->x - BRIDGE_X[0]) + fabsf(tx - BRIDGE_X[0]);
            float c1 = fabsf(e->x - BRIDGE_X[1]) + fabsf(tx - BRIDGE_X[1]);
            float bx = c0 <= c1 ? BRIDGE_X[0] : BRIDGE_X[1];
            if (fabsf(e->x - bx) > 0.55f) { gx = bx; gy = cur == 0 ? RIVER_LO - 0.45f : RIVER_HI + 0.45f; }
            else { gx = bx; gy = tb == 0 ? RIVER_LO - 0.6f : RIVER_HI + 0.6f; }
        }
    }
    float dx = gx - e->x, dy = gy - e->y, d = sqrtf(dx * dx + dy * dy);
    if (d < 1e-4f) return;
    float st = spd * DT; if (st > d) st = d;
    e->x += dx / d * st; e->y += dy / d * st;
    e->run += st;
}

static void unit_step(G *g, int idx) {
    E *e = &g->w[idx];
    if (e->dead) return;
    if (e->cd > 0.f) e->cd -= DT;
    if (e->deployT > 0.f) { e->deployT -= DT; return; }
    if (e->hasLife) { e->lifeT -= DT; if (e->lifeT <= 0.f) { die(g, e); return; } }
    if (e->stunT > 0.f) { e->stunT -= DT; return; }
    if (e->tower) {
        if (!e->princess && !g->kingAct[e->side]) {
            for (int j = 0; j < g->n; j++) { E *q = &g->w[j]; if (q->tower && q->princess && q->side == e->side && q->dead) g->kingAct[e->side] = 1; }
            if (!g->kingAct[e->side]) return;
        }
    }
    /* spawners */
    if (e->spN > 0 && e->spU >= 0 && e->spInt > 0.f) {
        e->spawnT -= DT;
        if (e->spawnT <= 0.f) {
            int ok = 1;
            if (e->spNeed) {
                ok = 0;
                for (int j = 0; j < g->n && !ok; j++) { E *o = &g->w[j]; if (!o->dead && o->side != e->side && distf(e->x, e->y, o->x, o->y) - o->rad <= e->rng) ok = 1; }
            }
            if (ok) { spawn_group(g, e->side, e->spU, e->spN, e->x, e->y + (e->side == 0 ? 0.9f : -0.9f), 0.5f, e->lm, 1); e->spawnT += e->spInt; }
            else e->spawnT = 0.f;
        }
    }
    if (e->kbT > 0.f) {   /* being pushed */
        e->x += e->kbx * DT; e->y += e->kby * DT; e->kbT -= DT;
        return;
    }
    if (e->spd <= 0.f && e->dmg <= 0.f) return;   /* collector, hut without attack */
    /* target */
    E *t = e->tgt ? byid(g, e->tgt, -1) : NULL;
    int locked = t && !t->dead && t->hp > 0.f && can_hit(e, t) && e->inr && in_range(e, t);
    if (!locked) {
        t = acquire(g, e);
        e->tgt = t ? t->id : 0;
    }
    if (!t) return;
    if (in_range(e, t)) {
        if (!e->inr) { e->inr = 1; if (e->cd < e->fh) e->cd = e->fh; }
        if (e->dmg > 0.f && e->cd <= 0.f) {
            float dmg = e->dmg;
            if (e->charged) { dmg *= e->chdmg > 0.f ? e->chdmg : 2.f; e->charged = 0; }
            e->run = 0.f;
            e->cd += e->hs;
            if (e->cd < 0.f) e->cd = 0.f;
            if (t->tower && e->bld) dmg = dmg;
            shoot(g, e, t, dmg);
            if (e->kami) { die(g, e); return; }
        }
    } else {
        e->inr = 0;
        if (e->spd <= 0.f) return;   /* towers and buildings do not walk */
        float spd = e->spd;
        if (e->chd > 0.f) {
            if (e->run >= e->chd) e->charged = 1;
            if (e->charged) spd *= e->chspd > 0.f ? e->chspd : 2.f;
        }
        walk(g, e, t->x, t->y, spd);
    }
}

/* push apart bodies, keep inside the arena, keep ground units out of the river */
static void resolve_bodies(G *g) {
    int n = g->n;
    for (int i = 0; i < n; i++) {
        E *a = &g->w[i];
        if (a->dead) continue;
        for (int j = i + 1; j < n; j++) {
            E *b = &g->w[j];
            if (b->dead) continue;
            if (a->fly != b->fly) continue;
            int sa = is_static(a), sb = is_static(b);
            if (sa && sb) continue;
            float dx = b->x - a->x, dy = b->y - a->y;
            float md = a->rad + b->rad;
            if (fabsf(dx) >= md || fabsf(dy) >= md) continue;
            float d2 = dx * dx + dy * dy;
            if (d2 >= md * md) continue;
            float d = sqrtf(d2);
            if (d < 1e-4f) { dx = (float)((i + j) & 1) - 0.5f; dy = 0.2f; d = sqrtf(dx * dx + dy * dy); }
            float ov = md - d; if (ov > 0.35f) ov = 0.35f;
            float fa, fb;
            if (sa) { fa = 0.f; fb = 1.f; } else if (sb) { fa = 1.f; fb = 0.f; }
            else { float s = a->mass + b->mass; fa = b->mass / s; fb = a->mass / s; }
            a->x -= dx / d * ov * fa; a->y -= dy / d * ov * fa;
            b->x += dx / d * ov * fb; b->y += dy / d * ov * fb;
        }
    }
    for (int i = 0; i < n; i++) {
        E *e = &g->w[i];
        if (e->dead || is_static(e)) continue;
        if (e->x < 0.3f) e->x = 0.3f; if (e->x > 17.7f) e->x = 17.7f;
        if (e->y < 0.3f) e->y = 0.3f; if (e->y > 31.7f) e->y = 31.7f;
        if (e->fly || e->jump) continue;
        if (e->y > RIVER_LO && e->y < RIVER_HI) {
            int onb = 0;
            for (int k = 0; k < 2; k++) if (fabsf(e->x - BRIDGE_X[k]) <= BRIDGE_HALF - 0.05f) onb = 1;
            if (!onb) e->y = (e->y < 16.f) ? RIVER_LO - 0.02f : RIVER_HI + 0.02f;
        }
    }
}

/* ---------------------------------------------------------------- spells */

static F *new_fx(G *g) {
    for (int i = 0; i < MAXF; i++) if (!g->fx[i].act) { memset(&g->fx[i], 0, sizeof(F)); g->fx[i].act = 1; return &g->fx[i]; }
    return NULL;
}

static int cmp_hp_desc_idx(const void *a, const void *b);
static G *CMPG;
static int cmp_hp_desc_idx(const void *a, const void *b) {
    float ha = CMPG->w[*(const int *)a].hp, hb = CMPG->w[*(const int *)b].hp;
    return ha < hb ? 1 : (ha > hb ? -1 : 0);
}

static void spell_hit(G *g, F *f) {
    int air = !f->gndOnly;
    if (f->maxT > 0) {   /* Lightning: the highest-hit-point targets in the area */
        int idx[MAXE], m = 0;
        for (int i = 0; i < g->n; i++) {
            E *o = &g->w[i];
            if (o->dead || o->side == f->side) continue;
            if (o->fly && !air) continue;
            if (distf(f->x, f->y, o->x, o->y) - o->rad > f->R) continue;
            idx[m++] = i;
        }
        CMPG = g; qsort(idx, m, sizeof(int), cmp_hp_desc_idx);
        for (int k = 0; k < m && k < f->maxT; k++) {
            E *o = &g->w[idx[k]];
            float d = f->dmg; if (o->tower && f->tpct >= 0.f) d = f->dmg * f->tpct / 100.f;
            if (f->stun > 0.f) stun(o, f->stun);
            hurt(g, o, d);
        }
        return;
    }
    splash(g, f->side, f->x, f->y, f->R, f->dmg, air, 1, f->stun, f->kb, f->tpct, 0);
}

static void step_fx(G *g) {
    for (int i = 0; i < MAXF; i++) {
        F *f = &g->fx[i];
        if (!f->act) continue;
        f->t += DT;
        if (f->t < f->delay) continue;
        float rel = f->t - f->delay;
        if (f->line > 0.f) {   /* rolling: Log / Barbarian Barrel */
            float front = rel * f->linespd; if (front > f->line) front = f->line;
            for (int k = 0; k < g->n; k++) {
                E *o = &g->w[k];
                if (o->dead || o->side == f->side || o->fly || o->tower || o->bld) continue;
                float dy = (o->y - f->y) * f->dirY;
                if (dy < -o->rad || dy - o->rad > front || fabsf(o->x - f->x) - o->rad > f->R) continue;
                int seen = 0;
                for (int h = 0; h < f->nhit; h++) if (f->hit[h] == o->id) seen = 1;
                if (seen || f->nhit >= 64) continue;
                f->hit[f->nhit++] = o->id;
                hurt(g, o, f->dmg);
                if (f->kb > 0.f) knock(o, o->x, f->y - f->dirY * 2.f, f->kb);
            }
            if (rel * f->linespd >= f->line) {
                if (f->spU >= 0 && !f->lineSpawned) { spawn_group(g, f->side, f->spU, f->spN, f->x, f->y + f->dirY * f->line, 0.3f, f->lm, 1); f->lineSpawned = 1; }
                f->act = 0;
            }
            continue;
        }
        if (f->waves > 0.5f) {   /* Arrows, Zap, Fireball, Rocket, Lightning ... */
            while (f->wdone < (int)(f->waves + 0.5f) && rel >= f->wdone * f->wgap) { spell_hit(g, f); f->wdone++; }
            if (f->wdone >= (int)(f->waves + 0.5f) && f->dur <= 0.f && f->spawnOver <= 0.f) {
                if (f->spU >= 0 && !f->lineSpawned) { spawn_group(g, f->side, f->spU, f->spN, f->x, f->y, 0.3f, f->lm, 1); f->lineSpawned = 1; }
                f->act = 0; continue;
            }
        } else if (f->dur <= 0.f && f->spawnOver <= 0.f) {   /* only summons (Goblin Barrel) */
            if (f->spU >= 0) spawn_group(g, f->side, f->spU, f->spN, f->x, f->y, 0.3f, f->lm, 1);
            f->act = 0; continue;
        }
        if (f->dur > 0.f) {   /* Tornado pull / Poison damage over time */
            if (rel > f->dur) { f->act = 0; continue; }
            if (f->pull > 0.f) {
                for (int k = 0; k < g->n; k++) {
                    E *o = &g->w[k];
                    if (o->dead || o->side == f->side || o->tower || o->bld) continue;
                    float d = distf(f->x, f->y, o->x, o->y);
                    if (d > f->R || d < 0.35f) continue;
                    float mv = f->pull * DT; if (mv > d) mv = d;
                    o->x += (f->x - o->x) / d * mv; o->y += (f->y - o->y) / d * mv;
                    o->inr = 0;
                }
            }
            if (f->dot > 0.f) {
                f->dotT -= DT;
                if (f->dotT <= 0.f) { f->dotT += 0.5f; splash(g, f->side, f->x, f->y, f->R, f->dot * 0.5f, 1, 1, 0.f, 0.f, f->tpct, 0); }
            }
            if (f->pull > 0.f && f->dot > 0.f) { /* tornado also ticks */ }
        }
        if (f->spawnOver > 0.f) {   /* Graveyard */
            if (rel > f->spawnOver) { f->act = 0; continue; }
            f->spawnT -= DT;
            if (f->spawnT <= 0.f && f->spU >= 0) {
                f->spawnT += f->spawnOver / (f->spN > 0 ? f->spN : 1);
                float a = rndf(g) * 6.283f, r = f->R * sqrtf(rndf(g));
                add_unit(g, f->side, f->spU, f->x + cosf(a) * r, f->y + sinf(a) * r, 0.5f, f->lm);
            }
        }
    }
}

/* pocket rule: cards may go past the river on the lane whose enemy princess tower has fallen */
static int FREEPLACE = 0;   /* scenarios may place anywhere */
static int legal_place(G *g, int side, float wx, float wy) {
    if (FREEPLACE) return 1;
    if (side == 0 ? wy <= 15.f : wy >= 17.f) return 1;
    int left = wx < 9.f;
    for (int i = 0; i < g->n; i++) {
        E *o = &g->w[i];
        if (o->tower && o->princess && o->side != side && ((o->x < 9.f) == left) && o->dead)
            return side == 0 ? wy <= 24.f : wy >= 8.f;
    }
    return 0;
}

static int cast_card(G *g, int side, int c, float x, float y) {
    const float *cd = D.C[c];
    float lm = cd[C_LM] * g->jit[side];
    int typ = D.type[c];
    if (typ != 1) {
        if (!legal_place(g, side, x, y)) return 0;
        for (int k = 0; k < (int)cd[C_NSUM]; k++) {
            int u = (int)cd[C_SU0 + k]; int n = (int)cd[C_SN0 + k];
            if (u < 0) continue;
            spawn_group(g, side, u, n, x, y, 0.f, lm, 1);
        }
        return 1;
    }
    F *f = new_fx(g);
    if (!f) return 0;
    f->side = side; f->c = c; f->x = x; f->y = y; f->lm = lm;
    f->delay = cd[C_DELAY]; f->waves = cd[C_WAVES]; f->wgap = cd[C_WGAP] > 0.f ? cd[C_WGAP] : 0.2f;
    f->dmg = cd[C_SPDMG] * lm; f->tpct = cd[C_TPCT] < 99.f ? cd[C_TPCT] : -1.f;
    f->R = cd[C_SPR]; f->maxT = (int)cd[C_MAXT]; f->stun = cd[C_STUN]; f->kb = cd[C_KB]; f->pull = cd[C_PULL];
    f->dur = cd[C_DUR]; f->dot = cd[C_DOT] * lm; f->line = cd[C_LINE]; f->linespd = cd[C_LINESPD] > 0.f ? cd[C_LINESPD] : 8.f;
    f->spawnOver = cd[C_SPAWNOVER]; f->gndOnly = (int)cd[C_GNDONLY];
    f->dirY = side == 0 ? 1.f : -1.f;
    f->spU = (int)cd[C_SU0]; f->spN = (int)cd[C_SN0];
    if (f->spU < 0) { f->spU = -1; f->spN = 0; }
    f->spawnT = 0.f; f->dotT = (f->dot > 0.f ? 0.5f : 0.f);
    if (cd[C_SPDMG] <= 0.f && f->dot <= 0.f && f->stun <= 0.f) f->waves = 0.f;
    if (f->line > 0.f) f->waves = 0.f;
    return 1;
}

static void step(G *g) {
    step_fx(g);
    step_projectiles(g);
    int n0 = g->n;
    for (int i = 0; i < n0; i++) unit_step(g, i);
    resolve_bodies(g);
    /* drop the dead (towers stay: their order is used by the policy code) */
    int k = 0;
    for (int i = 0; i < g->n; i++) {
        E *e = &g->w[i];
        if (e->dead && !e->tower) continue;
        if (k != i) g->w[k] = *e;
        k++;
    }
    g->n = k;
}
typedef struct { float x, y, v; } V;
typedef struct {
    float sf[SF];
    V en[MAXE]; int nen;
    V al[MAXE]; int nal;
    float threatL, threatR, pushL, pushR;
    int pdeadE[2];
} View;

static void history_features(const G *g, int observer, float *f) {
    for (int k = 0; k < 8 + MEM_CARD_FEATURES; k++) f[k] = 0.f;

    int side = 1 - observer;
    int total = g->history_n[side];
    if (total <= 0) {
        f[5] = 1.f;
        return;
    }

    int n = total < 8 ? total : 8;
    int start = total - n;
    const HistPlay *h = g->history[side];

    float costSum = 0.f, recentSpend = 0.f;
    float leftCost = 0.f, rightCost = 0.f, weightedSpend = 0.f;

    for (int j = 0; j < n; j++) {
        const HistPlay *p = &h[start + j];
        float cost = (float)(p->cost > 0 ? p->cost : 1);
        float age = fmaxf(0.f, g->t - p->t);
        float localX = observer == 0 ? p->x : 18.f - p->x;

        costSum += cost;
        if (localX < 9.f) leftCost += cost;
        else rightCost += cost;

        if (age <= 8.f) recentSpend += cost;
        weightedSpend += cost * expf(-age / 10.f);
    }

    f[0] = (float)n / 8.f;
    f[1] = costSum / (float)n / 10.f;
    f[2] = fminf(recentSpend / 20.f, 1.f);

    float laneTotal = leftCost + rightCost;
    f[3] = laneTotal > 0.f ? (leftCost - rightCost) / laneTotal : 0.f;

    if (n >= 2) {
        float elapsed = h[total - 1].t - h[start].t;
        f[4] = fminf(elapsed / (float)(n - 1) / 10.f, 1.f);
    }

    float latestAge = fmaxf(0.f, g->t - h[total - 1].t);
    f[5] = fminf(latestAge / 30.f, 1.f);
    f[6] = (float)(h[total - 1].cost > 0 ? h[total - 1].cost : 1) / 10.f;
    f[7] = fminf(weightedSpend / 20.f, 1.f);

    /* Exact opponent-card memory: normalized distribution of last 32 plays. */
    int mn = total < 32 ? total : 32;
    int mstart = total - mn;
    for (int j = mstart; j < total; j++) {
        int card = h[j].card;
        if (card >= 0 && card < MEM_CARD_FEATURES && mn > 0)
            f[8 + card] += 1.f / (float)mn;
    }
}

static void make_view(G *g, int s, float oppGuess, View *v) {
    memset(v, 0, sizeof(View));
    float hpf[4] = {1, 1, 1, 1};
    int cm = 0, ct = 0;
    for (int i = 0; i < g->n; i++) {
        E *e = &g->w[i];
        float vx = s == 0 ? e->x : 18.f - e->x;
        float vy = s == 0 ? e->y : 32.f - e->y;
        if (e->tower) {
            float f = fmaxf(e->hp, 0.f) / e->maxhp;
            int own = e->side == s;
            if (e->princess) {
                int left = vx < 9.f;
                int idx = own ? (left ? 0 : 1) : (left ? 2 : 3);
                hpf[idx] = f;
                if (e->hp <= 0.f) { if (own) ct++; else cm++; }
            } else if (e->hp <= 0.f) { if (own) ct += 3; else cm += 3; }
            continue;
        }
        if (e->hp <= 0.f) continue;
        float tx = floorf(vx) + 0.5f, ty = floorf(vy) + 0.5f;
        if (e->side == s) { v->al[v->nal++] = (V){tx, ty, e->value}; if (ty >= 16.f) { if (tx < 9.f) v->pushL += e->value; else v->pushR += e->value; } }
        else { v->en[v->nen++] = (V){tx, ty, e->value}; if (ty <= 16.f) { if (tx < 9.f) v->threatL += e->value; else v->threatR += e->value; } }
    }
    float el = fminf(g->t, 300.f);
    v->sf[0] = g->elixir[s] / 10.f;
    v->sf[1] = el / 300.f;
    v->sf[2] = g->t >= 120.f ? 1.f : 0.f;
    v->sf[3] = hpf[0]; v->sf[4] = hpf[1]; v->sf[5] = hpf[2]; v->sf[6] = hpf[3];
    v->sf[7] = (cm - ct) / 3.f;
    v->sf[8] = oppGuess / 10.f;
    v->sf[9] = fminf(v->threatL / 10.f, 1.5f); v->sf[10] = fminf(v->threatR / 10.f, 1.5f);
    v->sf[11] = fminf(v->pushL / 10.f, 1.5f); v->sf[12] = fminf(v->pushR / 10.f, 1.5f);
    history_features(g, s, &v->sf[13]);
    v->pdeadE[0] = hpf[2] <= 0.f; v->pdeadE[1] = hpf[3] <= 0.f;
}

static void action_feats(G *g, int s, const View *v, int card, int tx, int ty, float *x) {
    memcpy(x, v->sf, sizeof(float) * SF);
    float *a = x + SF;
    a[0] = D.cost[card] / 10.f;
    a[1] = (g->elixir[s] - D.cost[card]) / 10.f;
    a[2] = D.type[card] == 1; a[3] = D.type[card] == 2; a[4] = D.type[card] == 0;
    for (int k = 0; k < 8; k++) a[5 + k] = D.cardF[card][k];
    a[13] = fabsf(tx - 8.5f) / 8.5f; a[14] = ty / 31.f;
    float cx = tx + 0.5f, cy = ty + 0.5f;
    float dn = 32.f, ev = 0.f, av = 0.f, sv = 0.f;
    for (int i = 0; i < v->nen; i++) {
        float dx = v->en[i].x - cx, dy = v->en[i].y - cy, d = sqrtf(dx * dx + dy * dy);
        if (d < dn) dn = d;
        if (d <= 4.f) ev += v->en[i].v;
        if (D.type[card] == 1 && D.spDmg[card] > 0.f && d <= D.spR[card] + 0.5f) sv += v->en[i].v;
    }
    for (int i = 0; i < v->nal; i++) {
        float dx = v->al[i].x - cx, dy = v->al[i].y - cy;
        if (sqrtf(dx * dx + dy * dy) <= 4.f) av += v->al[i].v;
    }
    a[15] = dn / 32.f; a[16] = fminf(ev / 10.f, 1.5f); a[17] = fminf(av / 10.f, 1.5f); a[18] = fminf(sv / 10.f, 1.5f);
    a[19] = fminf((tx < 9 ? v->threatL : v->threatR) / 10.f, 1.5f);
}

static const int GX[5] = {3, 6, 9, 11, 14};
static const int GY[4] = {3, 7, 11, 14};

/* candidates of a card: own-half grid, plus for spells the enemy towers and the three most valuable enemy units */
static int candidates(const View *v, int card, int (*out)[2]) {
    int n = 0;
    for (int yi = 0; yi < 4; yi++) for (int xi = 0; xi < 5; xi++) { out[n][0] = GX[xi]; out[n][1] = GY[yi]; n++; }
    if (D.type[card] == 1) {
        out[n][0] = 3; out[n][1] = 25; n++;
        out[n][0] = 14; out[n][1] = 25; n++;
        int used[3] = {-1, -1, -1};
        for (int k = 0; k < 3; k++) {
            int bi = -1; float bv = -1.f;
            for (int i = 0; i < v->nen; i++) {
                if (i == used[0] || i == used[1] || i == used[2]) continue;
                if (v->en[i].v > bv) { bv = v->en[i].v; bi = i; }
            }
            if (bi < 0) break;
            used[k] = bi;
            int cx = (int)v->en[bi].x, cy = (int)v->en[bi].y - 1;
            if (cy < 0) cy = 0; if (cy > 31) cy = 31; if (cx > 17) cx = 17;
            out[n][0] = cx; out[n][1] = cy; n++;
        }
    }
    return n;
}

/* ---------------------------------------------------------------- policies */

static inline float nn_score(const float *th, const float *x) {
    const float *W1 = th, *b1 = W1 + F_IN * H, *w2 = b1 + H, *b2 = w2 + H;
    float out = *b2;
    for (int h = 0; h < H; h++) {
        float s = b1[h];
        const float *w = W1 + h * F_IN;
        for (int i = 0; i < F_IN; i++) s += w[i] * x[i];
        out += w2[h] * tanhf(s);
    }
    return out;
}

static inline float wait_score(const float *th, const float *sf) {
    const float *ww = th + F_IN * H + H + H + 1;
    float s = ww[SF];
    for (int i = 0; i < SF; i++) s += ww[i] * sf[i];
    return s;
}

/* returns 1 and fills slot / tile when it wants to play */
static int policy_nn(G *g, int s, const float *th, float oppGuess, int *slot, int *tx, int *ty) {
    View v; make_view(g, s, oppGuess, &v);
    float bestS = wait_score(th, v.sf);
    int play = 0;
    float x[F_IN];
    int cand[40][2];
    for (int i = 0; i < 4; i++) {
        int c = g->hand[s][i];
        if (c < 0 || D.cost[c] > g->elixir[s]) continue;
        int nc = candidates(&v, c, cand);

        /* Extra spell candidates: centers of enemy clusters.
           Existing NN features and weights remain unchanged. */
        if (D.type[c] == 1 && D.spR[c] > 0.5f) {
            int added = 0;
            float radius = D.spR[c];
            for (int ci = 0; ci < v.nen && added < 8 && nc < 40; ci++) {
                float sx = 0.f, sy = 0.f, sw = 0.f;
                int count = 0;
                for (int j = 0; j < v.nen; j++) {
                    float dx = v.en[j].x - v.en[ci].x;
                    float dy = v.en[j].y - v.en[ci].y;
                    if (sqrtf(dx*dx + dy*dy) <= radius * 0.85f) {
                        float w = v.en[j].v > 0.05f ? v.en[j].v : 0.05f;
                        sx += v.en[j].x * w;
                        sy += v.en[j].y * w;
                        sw += w;
                        count++;
                    }
                }
                if (count < 2 || sw <= 0.f) continue;

                int cx = (int)(sx / sw);
                int cy = (int)(sy / sw) - 1;
                if (cx < 0) cx = 0;
                if (cx > 17) cx = 17;
                if (cy < 0) cy = 0;
                if (cy > 31) cy = 31;

                int duplicate = 0;
                for (int z = 0; z < nc; z++) {
                    if (cand[z][0] == cx && cand[z][1] == cy) {
                        duplicate = 1;
                        break;
                    }
                }
                if (!duplicate) {
                    cand[nc][0] = cx;
                    cand[nc][1] = cy;
                    nc++;
                    added++;
                }
            }
        }

        for (int k = 0; k < nc; k++) {
            action_feats(g, s, &v, c, cand[k][0], cand[k][1], x);
            float sc = nn_score(th, x);
            if (sc > bestS) { bestS = sc; *slot = i; *tx = cand[k][0]; *ty = cand[k][1]; play = 1; }
        }
    }
    return play;
}

/* a sturdier scripted player: it answers every real attack at once (cheapest card that is strong enough, in front of the
 * attacked tower), uses spells on clusters, keeps a little elixir in reserve, and pushes only when elixir is nearly full */
static int policy_script(G *g, int s, float oppGuess, int *slot, int *tx, int *ty) {
    View v; make_view(g, s, oppGuess, &v);
    float tL = v.threatL, tR = v.threatR;
    float el = g->elixir[s];
    int bi = -1, bx = 9, by = 8;
    float threat = tL > tR ? tL : tR;
    if (threat >= 0.6f) {
        int left = tL >= tR;
        float bestCost = 1e9f;
        float need = threat * 0.7f;           /* the answer must be worth most of the attack */
        for (int i = 0; i < 4; i++) {
            int c = g->hand[s][i];
            if (c < 0 || D.cost[c] > el) continue;
            if (D.type[c] == 1) {
                if (D.spDmg[c] <= 0.f) continue;
                for (int k = 0; k < v.nen; k++) {
                    float sv = 0.f;
                    for (int j = 0; j < v.nen; j++) {
                        float dx = v.en[j].x - v.en[k].x, dy = v.en[j].y - v.en[k].y;
                        if (sqrtf(dx * dx + dy * dy) <= D.spR[c]) sv += v.en[j].v;
                    }
                    if (sv >= D.cost[c] * 0.9f && D.cost[c] < bestCost) { bestCost = D.cost[c]; bi = i; bx = (int)v.en[k].x; by = (int)v.en[k].y - 1; if (by < 0) by = 0; }
                }
            } else {
                float pw = (D.cardF[c][0] + D.cardF[c][1]) * 3.f;   /* hit points and damage of the card */
                if (pw >= need * 0.5f && D.cost[c] < bestCost) { bestCost = D.cost[c]; bi = i; bx = left ? 3 : 14; by = D.type[c] == 2 ? 9 : 9; }
            }
        }
        if (bi < 0) {                         /* nothing strong enough: the best card we can afford */
            float bp = -1.f;
            for (int i = 0; i < 4; i++) {
                int c = g->hand[s][i];
                if (c < 0 || D.cost[c] > el || D.type[c] == 1) continue;
                float pw = D.cardF[c][0] + D.cardF[c][1];
                if (pw > bp) { bp = pw; bi = i; bx = left ? 3 : 14; by = 9; }
            }
        }
        if (bi >= 0 && D.type[g->hand[s][bi]] != 1) {
            float low = 99.f;
            for (int k = 0; k < v.nen; k++) {
                if ((v.en[k].x < 9.f) != left || v.en[k].y > 16.f || v.en[k].y >= low) continue;
                low = v.en[k].y; bx = (int)v.en[k].x; by = (int)low - 1;
            }
            if (by < 1) by = 1; if (by > 14) by = 14; if (bx > 17) bx = 17; if (bx < 0) bx = 0;
        }
    } else if (el >= 8.5f) {
        int left = (v.pdeadE[0] && !v.pdeadE[1]) ? 1 : (v.pdeadE[1] && !v.pdeadE[0]) ? 0 : (v.pushL <= v.pushR);
        int heavy = -1, cheap = -1;
        for (int i = 0; i < 4; i++) {
            int c = g->hand[s][i];
            if (c < 0 || D.cost[c] > el || D.type[c] == 1) continue;
            if (D.cost[c] >= 3 && (heavy < 0 || D.cost[c] > D.cost[g->hand[s][heavy]])) heavy = i;
            if (D.cost[c] <= 2 && (cheap < 0 || D.cost[c] < D.cost[g->hand[s][cheap]])) cheap = i;
        }
        if (heavy >= 0) { bi = heavy; bx = left ? 3 : 14; by = 4; }
        else if (cheap >= 0) { bi = cheap; bx = left ? 3 : 14; by = 11; }
    }
    if (bi < 0) return 0;
    *slot = bi; *tx = bx; *ty = by;
    return 1;
}


/* ---------------------------------------------------------------- one game */

static int crowns_of(G *g, int side) { /* crowns won BY side (a fallen king tower is three crowns in all) */
    int c = 0;
    for (int i = 0; i < g->n; i++) {
        E *e = &g->w[i];
        if (e->tower && e->side != side && e->dead) { if (!e->princess) return 3; c++; }
    }
    return c;
}

static float tower_frac(G *g, int side) {
    float hp = 0, mx = 0;
    for (int i = 0; i < g->n; i++) { E *e = &g->w[i]; if (e->tower && e->side == side) { hp += fmaxf(e->hp, 0.f); mx += e->maxhp; } }
    return mx > 0 ? hp / mx : 0;
}

static float weakest_tower(G *g, int side) {   /* the lowest remaining tower hit points (a fallen tower counts as zero) */
    float m = 1e9f;
    for (int i = 0; i < g->n; i++) { E *e = &g->w[i]; if (e->tower && e->side == side) { float h = fmaxf(e->hp, 0.f); if (h < m) m = h; } }
    return m;
}

static float elixir_rate(float t) { return t < 120.f ? 1.f / 2.8f : (t < 240.f ? 1.f / 1.4f : 1.f / 0.93f); }

static void init_game(G *g, uint64_t seed) {
    memset(g, 0, sizeof(G));
    g->rs = seed * 2654435761ULL + 88172645463325252ULL; rnd(g); rnd(g);
    add_tower(g, 0, 3.5f, 6.5f, 1); add_tower(g, 0, 14.5f, 6.5f, 1); add_tower(g, 0, 9.f, 2.5f, 0);
    add_tower(g, 1, 3.5f, 25.5f, 1); add_tower(g, 1, 14.5f, 25.5f, 1); add_tower(g, 1, 9.f, 29.5f, 0);
    for (int s = 0; s < 2; s++) g->jit[s] = 1.f + (rndf(g) - 0.5f) * 2.f * CFG.jitter;
}

static void deal_cards(G *g, int s, const int *deck) {
    int d[8]; memcpy(d, deck, sizeof(d));
    for (int i = 7; i > 0; i--) { int j = (int)(rnd(g) % (i + 1)); int t = d[i]; d[i] = d[j]; d[j] = t; }
    for (int i = 0; i < 4; i++) { g->hand[s][i] = d[i]; g->queue[s][i] = d[4 + i]; }
    g->elixir[s] = CFG.startElixir;
}

/* play slot of side s: returns 1 when the card was played */
static int play_slot(G *g, int s, int slot, int tx, int ty) {
    int c = g->hand[s][slot];
    if (c < 0 || D.cost[c] > g->elixir[s]) return 0;
    float wx = s == 0 ? tx + 0.5f : 17.5f - tx;
    float wy = s == 0 ? ty + 0.5f : 31.5f - ty;
    if (!cast_card(g, s, c, wx, wy)) return 0;

    /* Record ALL opponent cards, including spells, for memory features. */
    {
        int n = g->history_n[s];
        if (n >= 32) {
            memmove(&g->history[s][0], &g->history[s][1],
                    31 * sizeof(HistPlay));
            n = 31;
        }
        g->history[s][n].t = g->t;
        g->history[s][n].x = wx;
        g->history[s][n].cost = D.cost[c];
        g->history[s][n].type = D.type[c];
        g->history[s][n].card = c;
        g->history_n[s] = n + 1;
    }

    if (TRON && TRN < 400) { TR[TRN][0] = g->t; TR[TRN][1] = (float)s; TR[TRN][2] = (float)c; TR[TRN][3] = (float)tx; TR[TRN][4] = (float)ty; TRN++; }
    g->elixir[s] -= D.cost[c];
    g->hand[s][slot] = g->queue[s][0];
    for (int k = 0; k < 3; k++) g->queue[s][k] = g->queue[s][k + 1];
    g->queue[s][3] = c;
    return 1;
}

/* side 0 plays thetaA (NN), side 1 plays modeB: 0 script, 1 NN(thB). seat decides which physical side A takes. */
static float play_game(const float *thA, int modeB, const float *thB, const int *deckA, const int *deckB, uint64_t seed, int seat, int *cA, int *cB) {
    G *gp = (G *)malloc(sizeof(G));
    G *g = gp;
    init_game(g, seed);
    g->waste[0] = g->waste[1] = 0.f;
    if (!WASTE_INIT) { const char *e = getenv("CRSIM_WASTE_PEN"); if (e) WASTE_PEN = (float)atof(e); WASTE_INIT = 1; }
    float oppEstimate[2] = {CFG.startElixir, CFG.startElixir};
    const int *decks[2];
    decks[seat] = deckA; decks[1 - seat] = deckB;
    for (int s = 0; s < 2; s++) deal_cards(g, s, decks[s]);
    float nextDecide[2] = {1.0f, 1.4f};
    int done = 0;
    while (g->t < 300.f && !done) {
        float rate = elixir_rate(g->t);
        for (int s = 0; s < 2; s++) {
            { float raw = g->elixir[s] + rate * DT; float cap = fminf(10.f, raw); g->waste[s] += raw - cap; g->elixir[s] = cap; }
            oppEstimate[s] = fminf(10.f, oppEstimate[s] + rate * DT);
        }
        for (int s = 0; s < 2; s++) {
            if (g->t < nextDecide[s]) continue;
            nextDecide[s] = g->t + 0.6f + rndf(g) * 0.6f;
            float guess = oppEstimate[s];
            if (guess < 0.f) guess = 0.f;
            if (guess > 10.f) guess = 10.f;
            int slot = 0, tx = 0, ty = 0, ok;
            if (s == seat) ok = policy_nn(g, s, thA, guess, &slot, &tx, &ty);
            else ok = modeB == 1 ? policy_nn(g, s, thB, guess, &slot, &tx, &ty) : policy_script(g, s, guess, &slot, &tx, &ty);
            if (!ok) continue;
            int playedCard = g->hand[s][slot];
            if (play_slot(g, s, slot, tx, ty) && playedCard >= 0) {
                oppEstimate[1 - s] -= D.cost[playedCard];
                if (oppEstimate[1 - s] < 0.f) oppEstimate[1 - s] = 0.f;
            }
        }
        step(g);
        g->t += DT;
        int c0 = crowns_of(g, 0), c1 = crowns_of(g, 1);
        if (c0 >= 3 || c1 >= 3) done = 1;
        if (g->t >= 180.f && c0 != c1) done = 1;
    }
    int c0 = crowns_of(g, 0), c1 = crowns_of(g, 1);
    float f0 = tower_frac(g, 0), f1 = tower_frac(g, 1);
    int ca = seat == 0 ? c0 : c1, cb = seat == 0 ? c1 : c0;
    float fa = seat == 0 ? f0 : f1, fb = seat == 0 ? f1 : f0;
    float tie = 0.f;
    if (c0 == c1 && CFG.tiebreak > 0.5f) {   /* tied after overtime: the player whose weakest tower is lower loses */
        float w0 = weakest_tower(g, 0), w1 = weakest_tower(g, 1);
        if (w0 != w1) tie = ((seat == 0 ? w0 > w1 : w1 > w0) ? 1.f : -1.f) * 0.05f;
    }
    float wasteA = g->waste[seat];
    free(gp);
    *cA = ca; *cB = cb;
    float sc = (ca - cb) / 3.f + 0.35f * (fa - fb) + tie;
    /* RoyaleFish-style personal overflow cost: 0.0225 per elixir wasted beyond a grace of 4 (trained seat only) */
    { float w = wasteA - 4.f; if (w > 0.f) sc -= WASTE_PEN * 0.0225f * w; }
    return sc > 1.f ? 1.f : (sc < -1.f ? -1.f : sc);
}

/* out[0]=mean score, out[1]=win rate, out[2]=draw rate, out[3]=mean crowns won - crowns lost */
void cr_eval(const float *thA, int modeB, const float *thB, const int *decks, int games, uint64_t seed, float *out) {
    double sum = 0, cd = 0; int win = 0, draw = 0;
    for (int i = 0; i < games; i++) {
        int ca, cb;
        float s = play_game(thA, modeB, thB, decks + i * 16, decks + i * 16 + 8, seed + (uint64_t)i * 7919ULL, i & 1, &ca, &cb);
        sum += s; cd += ca - cb;
        if (s > 0.02f) win++; else if (s > -0.02f) draw++;
    }
    out[0] = (float)(sum / games); out[1] = (float)win / games; out[2] = (float)draw / games; out[3] = (float)(cd / games);
}

/* debugging: play one game with the trace on; returns the number of plays recorded */
int cr_trace(const float *thA, int modeB, const float *thB, const int *decks, uint64_t seed, int seat, float *out, float *result) {
    TRON = 1; TRN = 0;
    int ca, cb;
    float sc = play_game(thA, modeB, thB, decks, decks + 8, seed, seat, &ca, &cb);
    TRON = 0;
    for (int i = 0; i < TRN; i++) for (int k = 0; k < 5; k++) out[i * 5 + k] = TR[i][k];
    result[0] = sc; result[1] = (float)ca; result[2] = (float)cb;
    return TRN;
}

/*
 * Scripted scenario for tests and for the comparison with recorded real games. plays = rows of 6 doubles:
 *   [time, side, card, world x, world y, free]   (free = 1: the card costs no elixir and ignores the placement rule)
 * Every `sample` seconds one row of  ROW  floats is written to out:
 *   [t, hp of the six towers, number of living non-tower units, then (x, y, hp, unit) of the first 10 of them]
 * Returns the number of rows.
 */
#define ROW 48
int cr_scenario(const double *plays, int nplays, float duration, float sample, uint64_t seed, float *out, int maxrows) {
    G *gp = (G *)malloc(sizeof(G));
    G *g = gp;
    init_game(g, seed);
    FREEPLACE = 1;
    for (int s = 0; s < 2; s++) { g->elixir[s] = 10.f; for (int i = 0; i < 4; i++) { g->hand[s][i] = -1; g->queue[s][i] = -1; } }
    int next = 0, rows = 0; float nextSample = 0.f;
    while (g->t <= duration + 1e-3f) {
        while (next < nplays && plays[next * 6] <= g->t + 1e-4f) {
            int s = (int)plays[next * 6 + 1], c = (int)plays[next * 6 + 2];
            cast_card(g, s, c, (float)plays[next * 6 + 3], (float)plays[next * 6 + 4]);
            next++;
        }
        if (g->t + 1e-4f >= nextSample && rows < maxrows) {
            float *r = out + rows * ROW; memset(r, 0, sizeof(float) * ROW);
            r[0] = g->t;
            for (int i = 0; i < 6; i++) r[1 + i] = fmaxf(g->w[i].hp, 0.f);
            int m = 0;
            for (int i = 6; i < g->n; i++) {
                E *e = &g->w[i]; if (e->dead) continue;
                if (m < 10) { r[8 + m * 4] = e->x; r[9 + m * 4] = e->y; r[10 + m * 4] = e->hp; r[11 + m * 4] = (float)e->u; }
                m++;
            }
            r[7] = (float)m;
            rows++; nextSample += sample;
        }
        step(g);
        g->t += DT;
    }
    FREEPLACE = 0;
    free(gp);
    return rows;
}
