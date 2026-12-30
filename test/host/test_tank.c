/* Host test for main/tank.c:
 *   gcc -std=c11 -Wall -Wextra -Werror -I main test/host/test_tank.c main/tank.c
 */
#include <assert.h>
#include <math.h>
#include <stdio.h>

#include "tank.h"

static int near(double a, double b, double tol) { return fabs(a - b) <= tol; }

int main(void)
{
    const float k = 0.18f;          /* L/h per unit */
    const double per_litre = 3600.0 / k; /* value_s per litre */
    tank_state_t t;
    tank_init(&t);
    assert(tank_is_valid(&t));
    tank_view_t v;

    /* Unknown level until a fill. */
    tank_add(&t, per_litre * 1.0, 40.0);
    tank_view(&t, k, 2.65f, &v);
    assert(!v.level_known && !v.range_valid);

    /* Fill to full (12 L tank): first reference, no suggestion yet. */
    float sk = 0.0f, est = 0.0f;
    assert(!tank_fill(&t, 7.0f, true, 12.0f, k, &sk, &est));
    tank_view(&t, k, 2.65f, &v);
    assert(v.level_known && near(v.remaining_l, 12.0, 1e-4));
    assert(v.range_valid && near(v.range_km, 12.0 / 2.65 * 100.0, 0.1)); /* baseline */
    assert(near(v.range_l_per_100km, 2.65, 1e-4));

    /* The first km barely move it: 1 km at 5 L/100km. */
    tank_state_t probe = t;
    tank_add(&probe, per_litre * 0.05, 1.0);
    tank_view(&probe, k, 2.65f, &v);
    assert(near(v.range_l_per_100km, (2.65 * 50.0 + 5.0) / 51.0, 1e-3) && v.range_l_per_100km < 2.72f);

    /* 100 km on 2.5 L: since-fill average takes over. */
    for (int i = 0; i < 100; ++i) tank_add(&t, per_litre * 0.025, 1.0);
    tank_view(&t, k, 2.65f, &v);
    assert(near(v.used_since_fill_l, 2.5, 1e-3) && near(v.remaining_l, 9.5, 1e-3));
    assert(v.avg_valid && near(v.avg_l_per_100km, 2.5, 1e-3));
    /* Range blends the 2.65 baseline (worth 50 km) with the 2.5 average. */
    assert(near(v.range_l_per_100km, (2.65 * 50.0 + 250.0) / 150.0, 1e-3));
    assert(near(v.range_km, 9.5 / 2.55 * 100.0, 0.5));

    /* Partial fill of 2 L: level 11.5, but the full reference stays. */
    assert(!tank_fill(&t, 2.0f, false, 12.0f, k, &sk, &est));
    tank_view(&t, k, 2.65f, &v);
    assert(near(v.remaining_l, 11.5, 1e-3) && v.km_since_fill == 0.0f);

    /* Another 1.5 L, then fill to full with 4.4 L at the pump: the board
     * counted 4.0 L since the last full, so the constant should be 10 %
     * higher. */
    tank_add(&t, per_litre * 1.5, 60.0);
    assert(tank_fill(&t, 4.4f, true, 12.0f, k, &sk, &est));
    printf("estimated %.3f L, suggested k %.4f\n", est, sk);
    assert(near(est, 4.0, 1e-3) && near(sk, 0.198, 1e-4));
    tank_view(&t, k, 2.65f, &v);
    assert(near(v.remaining_l, 12.0, 1e-4));

    /* Remaining never goes negative; direct level setting works. */
    tank_add(&t, per_litre * 20.0, 10.0);
    tank_view(&t, k, 2.65f, &v);
    assert(v.remaining_l == 0.0f);
    tank_set_level(&t, 6.0f);
    tank_view(&t, k, 2.65f, &v);
    assert(near(v.remaining_l, 6.0, 1e-4));

    /* Garbage from storage is rejected. */
    tank_state_t bad = t;
    bad.magic = 0;
    assert(!tank_is_valid(&bad));

    /* Fill-up history and real consumption, partial fills included. */
    {
        tank_state_t s;
        tank_log_t log;
        tank_init(&s);
        tank_log_init(&log);
        assert(tank_log_is_valid(&log));
        tank_fill_rec_t r;
        float l100 = 0.0f;
        assert(!tank_log_get(&log, 0, &r));

        /* First fill to full: nothing to close yet. */
        const tank_fill_rec_t *p = tank_log_fill(&log, &s, 7.0f, true, k, 0.0f);
        assert(p->seq == 1 && p->full && !p->closed && !tank_rec_real_l100(p, &l100));
        /* Same fill with the rider's km: real from this fill's litres. */
        tank_log_t first;
        tank_log_init(&first);
        p = tank_log_fill(&first, &s, 14.0f, true, k, 550.0f);
        assert(!p->closed && tank_rec_real_l100(p, &l100) && near(l100, 2.5455, 1e-3));
        /* A partial fill never has one, km or not. */
        p = tank_log_fill(&first, &s, 3.0f, false, k, 100.0f);
        assert(!tank_rec_real_l100(p, &l100));
        tank_fill(&s, 7.0f, true, 12.0f, k, NULL, NULL);

        /* 100 km on 2.5 L (board), then 2 L partial. */
        for (int i = 0; i < 100; ++i) tank_add(&s, per_litre * 0.025, 1.0);
        p = tank_log_fill(&log, &s, 2.0f, false, k, 0.0f);
        assert(!p->closed && near(p->km, 100.0, 1e-3) && near(p->est_l, 2.5, 1e-3));
        assert(tank_rec_est_l100(p, &l100) && near(l100, 2.5, 1e-3));
        assert(near(log.pump_since_full_l, 2.0, 1e-6));
        tank_fill(&s, 2.0f, false, 12.0f, k, NULL, NULL);

        /* 60 km on 1.5 L (board), fill to full with 4.4 L: the pump put
         * 6.4 L in over 160 km, the board counted 4.0 L. */
        tank_add(&s, per_litre * 1.5, 60.0);
        /* The rider's trip meter says 200 km (the board missed 40 without
         * a speed source): real uses 200, the estimate the board's 160. */
        tank_log_t log2 = log;
        const tank_fill_rec_t *q = tank_log_fill(&log2, &s, 4.4f, true, k, 200.0f);
        assert(tank_rec_real_l100(q, &l100) && near(l100, 3.2, 1e-3));
        assert(tank_rec_est_l100(q, &l100) && near(l100, 2.5, 1e-3));
        p = tank_log_fill(&log, &s, 4.4f, true, k, 0.0f);
        assert(p->closed && near(p->km, 160.0, 1e-3) && near(p->est_l, 4.0, 1e-3));
        assert(near(p->pump_span_l, 6.4, 1e-4));
        assert(tank_rec_real_l100(p, &l100) && near(l100, 4.0, 1e-3));
        assert(tank_rec_est_l100(p, &l100) && near(l100, 2.5, 1e-3));
        assert(log.pump_since_full_l == 0.0f && p->k_x1000 == 180);
        float sk2 = 0.0f, est2 = 0.0f;
        assert(tank_fill(&s, p->pump_span_l, true, 12.0f, k, &sk2, &est2));
        assert(near(sk2, k * 6.4 / 4.0, 1e-4));

        /* Ring keeps the newest TANK_LOG_LEN, newest first. */
        for (int i = 0; i < TANK_LOG_LEN + 3; ++i) tank_log_fill(&log, &s, 1.0f, false, k, 0.0f);
        assert(log.seq == 3 + TANK_LOG_LEN + 3);
        assert(tank_log_get(&log, 0, &r) && r.seq == log.seq);
        assert(tank_log_get(&log, TANK_LOG_LEN - 1, &r) && r.seq == log.seq - TANK_LOG_LEN + 1);
        assert(!tank_log_get(&log, TANK_LOG_LEN, &r));

        tank_log_t badlog = log;
        badlog.magic = 0;
        assert(!tank_log_is_valid(&badlog));
    }

    printf("tank: all tests passed\n");
    return 0;
}
