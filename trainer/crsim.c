/*
 * crsim.c - a fast Clash Royale-like simulator plus a small neural policy, written to train the bot on any computer
 * (Google Colab / Kaggle from a phone browser). One game of 5 minutes takes a few milliseconds, so one CPU core can play
 * hundreds of thousands of games a day. The unit and card numbers come from the app's own sim_units.json / sim_cards.json
 * (see data_pack.py), so what the trainer learns uses the same data as the bot.
 *
 * Build:  gcc -O3 -march=native -shared -fPIC -o libcrsim.so crsim.c -lm
 */
#include <math.h>
#include <string.h>
#include <stdint.h>
#include <stdlib.h>

#define NU 160
#define NC 200
#define MAXE 140
#define SF 13
#define AF 20
#define F_IN (SF + AF)
#define H 24
#define NPARAM (F_IN * H + H + H + 1 + SF + 1)
#define LV 2.2f

typedef struct {
    int nu, nc;
    float hp[NU], dmg[NU], hs[NU], spd[NU], rng[NU], sight[NU], area[NU], life[NU], deploy[NU], spInt[NU], value[NU];
    int fly[NU], bld[NU], air[NU], gnd[NU], onlyB[NU], spN[NU], spU[NU];
    int cost[NC], type[NC], nsum[NC], sumU[NC][4], sumN[NC][4], spellMax[NC];
    float spDmg[NC], spR[NC], spTower[NC], cardF[NC][8];
} Data;
static Data D;
/* optional trace of the plays of one game (debugging): t, side, card, tx, ty */
static float TR[400][5]; static int TRN = 0, TRON = 0;

typedef struct {
    int side, u, tower, princess, alive_flag;
    int fly, bld, air, gnd, onlyB, spN, spU, hasLife;
    float x, y, hp, maxhp, cd, deploy, life, spawnT, dmg, sight, rng, hs, spd, area, spInt, value;
} E;

typedef struct {
    E w[MAXE];
    int n;
    float elixir[2];
    int hand[2][4], queue[2][4];
    int kingAct[2];
    float t;
    uint64_t rs;
} G;

static inline uint64_t rnd(G *g) {
    g->rs ^= g->rs << 13; g->rs ^= g->rs >> 7; g->rs ^= g->rs << 17;
    return g->rs;
}
static inline float rndf(G *g) { return (float)((rnd(g) >> 11) * (1.0 / 9007199254740992.0)); }

int cr_nparam(void) { return NPARAM; }
int cr_nfeat(void) { return F_IN; }

/* blob: [nu, nc, units: 20 each, cards: 23 each] as doubles */
int cr_load(const double *b, int len) {
    int nu = (int)b[0], nc = (int)b[1];
    if (nu > NU || nc > NC) return -1;
    if (len < 2 + nu * 20 + nc * 23) return -2;
    memset(&D, 0, sizeof(D));
    D.nu = nu; D.nc = nc;
    const double *p = b + 2;
    for (int i = 0; i < nu; i++, p += 20) {
        D.hp[i] = p[0]; D.dmg[i] = p[1]; D.hs[i] = p[2]; D.spd[i] = p[4]; D.rng[i] = p[5]; D.sight[i] = p[6];
        D.fly[i] = (int)p[7]; D.bld[i] = (int)p[8]; D.air[i] = (int)p[9]; D.gnd[i] = (int)p[10]; D.onlyB[i] = (int)p[11];
        D.area[i] = p[12]; D.life[i] = p[13]; D.deploy[i] = p[14]; D.spN[i] = (int)p[16]; D.spU[i] = (int)p[17];
        D.spInt[i] = p[18]; D.value[i] = p[19];
    }
    for (int c = 0; c < nc; c++, p += 23) {
        D.cost[c] = (int)p[0]; D.type[c] = (int)p[1]; D.spDmg[c] = p[2]; D.spR[c] = p[3]; D.spTower[c] = p[4];
        D.spellMax[c] = (int)p[5]; D.nsum[c] = (int)p[6];
        for (int k = 0; k < 4; k++) { D.sumU[c][k] = (int)p[7 + k]; D.sumN[c][k] = (int)p[11 + k]; }
        for (int k = 0; k < 8; k++) D.cardF[c][k] = p[15 + k];
    }
    return 0;
}

/* ---------------------------------------------------------------- world */

static inline float dst(const E *a, float x, float y) {
    float dx = a->x - x, dy = a->y - y;
    return sqrtf(dx * dx + dy * dy);
}

static E *add_tower(G *g, int side, float x, float y, int princess) {
    E *e = &g->w[g->n++];
    memset(e, 0, sizeof(E));
    e->side = side; e->u = -1; e->tower = 1; e->princess = princess;
    e->x = x; e->y = y;
    e->maxhp = e->hp = (princess ? 1400.f : 2400.f) * LV;
    e->dmg = 50.f * LV; e->hs = princess ? 0.8f : 1.0f;
    e->rng = e->sight = princess ? 7.5f : 7.0f;
    e->fly = 0; e->bld = 1; e->air = 1; e->gnd = 1; e->onlyB = 0;
    return e;
}

static E *add_unit(G *g, int side, int u, float x, float y, float deploy) {
    if (g->n >= MAXE || u < 0 || u >= D.nu) return NULL;
    E *e = &g->w[g->n++];
    memset(e, 0, sizeof(E));
    e->side = side; e->u = u; e->x = x; e->y = y;
    e->maxhp = e->hp = fmaxf(D.hp[u] * LV, 1.f);
    e->dmg = D.dmg[u] * LV; e->hs = D.hs[u]; e->spd = D.spd[u]; e->rng = D.rng[u]; e->sight = D.sight[u];
    e->fly = D.fly[u]; e->bld = D.bld[u]; e->air = D.air[u]; e->gnd = D.gnd[u]; e->onlyB = D.onlyB[u];
    e->area = D.area[u]; e->spN = D.spN[u]; e->spU = D.spU[u]; e->spInt = D.spInt[u];
    e->hasLife = D.life[u] > 0.f; e->life = D.life[u]; e->deploy = deploy; e->value = D.value[u];
    return e;
}

static inline int can_hit(const E *a, const E *t) {
    if (t->hp <= 0.f) return 0;
    if (t->fly && !a->air) return 0;
    if (!t->fly && !a->gnd) return 0;
    if (a->onlyB && !t->bld) return 0;
    return 1;
}

static void deal(G *g, E *a, E *t) {
    if (a->area > 0.f) {
        for (int i = 0; i < g->n; i++) {
            E *o = &g->w[i];
            if (o->side != a->side && o->hp > 0.f && can_hit(a, o) && dst(o, t->x, t->y) <= a->area) o->hp -= a->dmg;
        }
    } else t->hp -= a->dmg;
}

static void step(G *g, float dt) {
    int n0 = g->n;
    for (int i = 0; i < n0; i++) {
        E *e = &g->w[i];
        if (e->hp <= 0.f) continue;
        if (e->deploy > 0.f) { e->deploy -= dt; continue; }
        if (e->hasLife) { e->life -= dt; if (e->life <= 0.f) { e->hp = 0.f; continue; } }
        /* Goblin Hut (the only 2.2 s spawner) works only while an enemy is within its range. */
        int idle = 0;
        if (e->spInt > 2.19f && e->spInt < 2.21f) {
            idle = 1;
            for (int j = 0; j < g->n; j++) {
                E *o = &g->w[j];
                float dx = o->x - e->x, dy = o->y - e->y;
                if (o->side != e->side && o->hp > 0.f && dx * dx + dy * dy <= 36.f) { idle = 0; break; }
            }
        }
        if (!idle && e->spN > 0 && e->spInt > 0.f) {
            e->spawnT += dt;
            if (e->spawnT >= e->spInt) {
                e->spawnT = 0.f;
                for (int k = 0; k < e->spN; k++) add_unit(g, e->side, e->spU, e->x + (k - e->spN / 2.f) * 0.5f, e->y, 0.5f);
            }
        }
        e->cd -= dt;
        if (e->tower && !e->princess && !g->kingAct[e->side]) continue;
        E *target = NULL;
        float best = e->sight;
        for (int j = 0; j < g->n; j++) {
            E *o = &g->w[j];
            if (o->side == e->side || !can_hit(e, o)) continue;
            float d = dst(o, e->x, e->y);
            if (d <= best) { best = d; target = o; }
        }
        if (e->tower) {
            if (target && best <= e->rng + 0.6f && e->cd <= 0.f) { deal(g, e, target); e->cd = e->hs; }
            continue;
        }
        if (!target) {
            float bd = 1e9f; E *bt = NULL;
            for (int j = 0; j < g->n; j++) {
                E *o = &g->w[j];
                if (o->side == e->side || o->hp <= 0.f || !o->tower || !can_hit(e, o)) continue;
                float lane = (fabsf(o->x - e->x) < 6.f || !o->princess) ? 0.f : 8.f;
                float d = dst(o, e->x, e->y) + lane;
                if (d < bd) { bd = d; bt = o; }
            }
            target = bt;
        }
        if (!target) continue;
        float d = dst(target, e->x, e->y);
        if (d <= e->rng + 0.6f) {
            if (e->cd <= 0.f) { deal(g, e, target); e->cd = e->hs; }
            continue;
        }
        if (e->bld || e->spd <= 0.f) continue;
        float tx = target->x, ty = target->y;
        if (!e->fly) {
            int crossed = e->side == 0 ? (e->y >= 16.f) : (e->y <= 15.f);
            int across = e->side == 0 ? (target->y > 16.f) : (target->y < 15.f);
            if (!crossed && across) { tx = e->x < 9.f ? 3.5f : 14.5f; ty = e->side == 0 ? 16.5f : 14.5f; }
        }
        float dx = tx - e->x, dy = ty - e->y;
        float len = sqrtf(dx * dx + dy * dy);
        if (len > 0.01f) {
            float s = fminf(e->spd * dt, len);
            e->x += dx / len * s; e->y += dy / len * s;
        }
    }
    /* the king wakes up when hit or when one of his princess towers falls */
    for (int s = 0; s < 2; s++) {
        if (g->kingAct[s]) continue;
        int dead = 0;
        for (int i = 0; i < g->n; i++) {
            E *e = &g->w[i];
            if (!e->tower || e->side != s) continue;
            if (!e->princess && e->hp < e->maxhp) g->kingAct[s] = 1;
            if (e->princess && e->hp <= 0.f) dead++;
        }
        if (dead) g->kingAct[s] = 1;
    }
    if (g->n > MAXE - 30) { /* drop the dead */
        int k = 0;
        for (int i = 0; i < g->n; i++) if (g->w[i].tower || g->w[i].hp > 0.f) g->w[k++] = g->w[i];
        g->n = k;
    }
}

static int cmp_hp_desc(const void *a, const void *b) {
    float x = (*(E *const *)a)->hp, y = (*(E *const *)b)->hp;
    return (x < y) - (x > y);
}

static int cast_card(G *g, int side, int c, float x, float y) {
    int any = 0;
    if (D.type[c] == 1 && D.spDmg[c] > 0.f) {
        float dmg = D.spDmg[c] * LV;
        E *hit[MAXE]; int nh = 0;
        for (int i = 0; i < g->n; i++) {
            E *o = &g->w[i];
            if (o->side == side || o->hp <= 0.f) continue;
            if (dst(o, x, y) > D.spR[c] + 0.5f) continue;
            hit[nh++] = o;
        }
        if (D.spellMax[c] > 0 && nh > D.spellMax[c]) { qsort(hit, nh, sizeof(E *), cmp_hp_desc); nh = D.spellMax[c]; }
        for (int i = 0; i < nh; i++) hit[i]->hp -= hit[i]->tower ? dmg * D.spTower[c] / 100.f : dmg;
        any = 1;
    }
    float deploy = D.type[c] == 1 ? 0.5f : 1.0f;
    for (int k = 0; k < D.nsum[c]; k++) {
        int u = D.sumU[c][k];
        if (u < 0) continue;
        int n = D.sumN[c][k];
        for (int i = 0; i < n; i++) {
            float ox = (i - (n - 1) / 2.f) * 0.55f;
            if (add_unit(g, side, u, x + ox, y, deploy)) any = 1;
        }
    }
    return any;
}

/* ---------------------------------------------------------------- the view of one side (it always sees itself at the bottom) */

typedef struct { float x, y, v; } V;
typedef struct {
    float sf[SF];
    V en[MAXE]; int nen;
    V al[MAXE]; int nal;
    float threatL, threatR, pushL, pushR;
    int pdeadE[2];
} View;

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

static int crowns_of(G *g, int side) { /* crowns won BY side */
    int c = 0;
    for (int i = 0; i < g->n; i++) {
        E *e = &g->w[i];
        if (e->tower && e->side != side && e->hp <= 0.f) c += e->princess ? 1 : 3;
    }
    return c;
}

static float tower_frac(G *g, int side) {
    float hp = 0, mx = 0;
    for (int i = 0; i < g->n; i++) { E *e = &g->w[i]; if (e->tower && e->side == side) { hp += fmaxf(e->hp, 0.f); mx += e->maxhp; } }
    return mx > 0 ? hp / mx : 0;
}

/* side 0 plays thetaA (NN), side 1 plays modeB: 0 script, 1 NN(thB). seat decides which physical side A takes. */
static float play_game(const float *thA, int modeB, const float *thB, const int *deckA, const int *deckB, uint64_t seed, int seat, int *cA, int *cB) {
    G g; memset(&g, 0, sizeof(g));
    g.rs = seed * 2654435761ULL + 88172645463325252ULL; rnd(&g); rnd(&g);
    add_tower(&g, 0, 3.5f, 6.5f, 1); add_tower(&g, 0, 14.5f, 6.5f, 1); add_tower(&g, 0, 9.f, 2.5f, 0);
    add_tower(&g, 1, 3.5f, 25.5f, 1); add_tower(&g, 1, 14.5f, 25.5f, 1); add_tower(&g, 1, 9.f, 29.5f, 0);
    const int *decks[2];
    decks[seat] = deckA; decks[1 - seat] = deckB;
    for (int s = 0; s < 2; s++) {
        int d[8]; memcpy(d, decks[s], sizeof(d));
        for (int i = 7; i > 0; i--) { int j = (int)(rnd(&g) % (i + 1)); int t = d[i]; d[i] = d[j]; d[j] = t; }
        for (int i = 0; i < 4; i++) { g.hand[s][i] = d[i]; g.queue[s][i] = d[4 + i]; }
        g.elixir[s] = 5.f;
    }
    float nextDecide[2] = {1.0f, 1.4f};
    const float dt = 0.2f;
    int done = 0;
    while (g.t < 300.f && !done) {
        float rate = g.t < 120.f ? 1.f / 2.8f : (g.t < 240.f ? 1.f / 1.4f : 1.f / 0.93f);
        for (int s = 0; s < 2; s++) g.elixir[s] = fminf(10.f, g.elixir[s] + rate * dt);
        for (int s = 0; s < 2; s++) {
            if (g.t < nextDecide[s]) continue;
            nextDecide[s] = g.t + 0.6f + rndf(&g) * 0.6f;
            float guess = g.elixir[1 - s] + (rndf(&g) - 0.5f) * 3.f;
            if (guess < 0) guess = 0; if (guess > 10) guess = 10;
            int slot = 0, tx = 0, ty = 0, ok;
            if (s == seat) ok = policy_nn(&g, s, thA, guess, &slot, &tx, &ty);
            else ok = modeB == 1 ? policy_nn(&g, s, thB, guess, &slot, &tx, &ty) : policy_script(&g, s, guess, &slot, &tx, &ty);
            if (!ok) continue;
            int c = g.hand[s][slot];
            if (c < 0 || D.cost[c] > g.elixir[s]) continue;
            if (D.type[c] != 1 && ty > 15) continue;
            float wx = s == 0 ? tx + 0.5f : 17.5f - tx;
            float wy = s == 0 ? ty + 0.5f : 31.5f - ty;
            if (!cast_card(&g, s, c, wx, wy)) continue;
            if (TRON && TRN < 400) { TR[TRN][0] = g.t; TR[TRN][1] = (float)s; TR[TRN][2] = (float)c; TR[TRN][3] = (float)tx; TR[TRN][4] = (float)ty; TRN++; }
            g.elixir[s] -= D.cost[c];
            g.hand[s][slot] = g.queue[s][0];
            for (int k = 0; k < 3; k++) g.queue[s][k] = g.queue[s][k + 1];
            g.queue[s][3] = c;
        }
        step(&g, dt);
        g.t += dt;
        int c0 = crowns_of(&g, 0), c1 = crowns_of(&g, 1);
        if (c0 >= 3 || c1 >= 3) done = 1;
        if (g.t >= 180.f && c0 != c1) done = 1;
    }
    int c0 = crowns_of(&g, 0), c1 = crowns_of(&g, 1);
    float f0 = tower_frac(&g, 0), f1 = tower_frac(&g, 1);
    int ca = seat == 0 ? c0 : c1, cb = seat == 0 ? c1 : c0;
    float fa = seat == 0 ? f0 : f1, fb = seat == 0 ? f1 : f0;
    *cA = ca; *cB = cb;
    float sc = (ca - cb) / 3.f + 0.35f * (fa - fb);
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
