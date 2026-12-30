#pragma once

/* Fuel tank level, range and fill-up calibration.
 *
 * Fuel is kept as the integral of the ECU's injection value over time
 * (value_s, see inj_meter.h), not as litres, so a corrected fuel constant
 * applies retroactively: litres = constant * value_s / 3600.
 *
 * Two counters run side by side:
 *   - since the last fill of any kind: remaining = level at that fill -
 *     litres used since, and the since-fill average for the range;
 *   - since the last fill to full: at the next fill to full, the litres
 *     the pump put in are exactly the fuel used in between, which gives a
 *     corrected fuel constant (suggested, never applied on its own).
 *
 * Pure C with no ESP-IDF dependencies. The caller persists tank_state_t. */

#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint32_t magic;            /* TANK_MAGIC when valid */
    bool level_known;          /* a fill has been recorded */
    bool full_ref;             /* a fill to full has been recorded */
    float level_at_fill_l;
    double value_s_since_fill;
    double km_since_fill;
    double value_s_since_full;
    double km_since_full;
} tank_state_t;

#define TANK_MAGIC 0x544E4B31u /* "TNK1" */

typedef struct {
    bool level_known;
    float remaining_l;
    float used_since_fill_l;
    float km_since_fill;
    bool avg_valid;            /* enough distance since the fill */
    float avg_l_per_100km;     /* since the fill */
    float range_l_per_100km;   /* what the range is computed with */
    bool range_valid;
    float range_km;
} tank_view_t;

/* Since-fill average is reported once this much distance is covered. */
#define TANK_AVG_MIN_KM 20.0f
/* The range consumption blends the baseline with the since-fill average,
 * the baseline weighing as much as this many km of riding:
 *   (baseline * TANK_BLEND_KM + litres since fill * 100) / (TANK_BLEND_KM + km)
 * so it follows the riding from the first metres without jumping, and is
 * mostly the real average after a couple of hundred km. */
#define TANK_BLEND_KM 50.0f
/* At a fill, the blended value becomes the new baseline when at least
 * this much was ridden since the previous fill. */
#define TANK_LEARN_MIN_KM 30.0f

void tank_init(tank_state_t *t);
bool tank_is_valid(const tank_state_t *t);

/* Each step: value_s fuel integral added and km travelled in it. */
void tank_add(tank_state_t *t, double value_s, double km);

/* A fill-up of litres. full: the tank is now full (the level becomes
 * capacity_l). With a previous fill to full, *suggested_k (when non-NULL)
 * gets the fuel constant that would have made the two match, and the
 * function returns true. */
bool tank_fill(tank_state_t *t, float litres, bool full, float capacity_l, float k_lph_per_unit,
               float *suggested_k, float *estimated_l);

/* Sets the level directly (e.g. read off the stock gauge). */
void tank_set_level(tank_state_t *t, float litres);

/* Fill-up history, kept beside tank_state_t (its own NVS blob, so the tank
 * state keeps its layout).
 *
 * Each FILL ADD / FILL FULL is one record. A fill to full that follows an
 * earlier fill to full "closes" a span: every litre the pump put in over
 * that span (the partial fills in between plus this one) is exactly the
 * fuel burnt over its km, which gives the real consumption,
 *   real L/100km = pump_span_l / km * 100,
 * next to the board's own estimate over the same span (est_l). The rider
 * can give the span's km from the bike's trip meter (km_user); real then
 * uses those, since the board only counts km while it has a speed source.
 * The injection integral (est_l) runs with or without a speed source. */
#define TANK_LOG_LEN 16
#define TANK_LOG_MAGIC 0x31474C54u /* "TLG1" */
/* Below this distance a closed span reports no real consumption. */
#define TANK_REAL_MIN_KM 1.0f

typedef struct {
    uint32_t seq;        /* fill number, 1 = first ever recorded */
    float pump_l;        /* litres put in at this fill */
    float km;            /* closed: km since the previous full; else since the previous fill */
    float est_l;         /* board estimate over the same km */
    float pump_span_l;   /* closed: all litres pumped since the previous full, this fill included */
    uint32_t k_x1000;    /* fuel constant in use, L/h x1000 per unit */
    float km_user;       /* km given by the rider for the span (bike's trip meter), 0 = none */
    uint8_t full;
    uint8_t closed;
    uint8_t pad[2];
} tank_fill_rec_t;

typedef struct {
    uint32_t magic;
    uint32_t seq;               /* fills recorded so far */
    float pump_since_full_l;    /* partial fills since the last fill to full */
    tank_fill_rec_t rec[TANK_LOG_LEN]; /* ring: newest at (seq - 1) % TANK_LOG_LEN */
} tank_log_t;

void tank_log_init(tank_log_t *log);
bool tank_log_is_valid(const tank_log_t *log);

/* Records a fill. Call it BEFORE tank_fill, with the tank state as it was
 * up to the pump. Returns the new record (inside log). For a closed span,
 * pass rec->pump_span_l to tank_fill as the litres, so the suggested
 * constant counts the partial fills too. */
const tank_fill_rec_t *tank_log_fill(tank_log_t *log, const tank_state_t *before, float litres,
                                     bool full, float k_lph_per_unit, float km_user);

/* i = 0 is the newest. False when there are fewer records. */
bool tank_log_get(const tank_log_t *log, uint32_t i, tank_fill_rec_t *out);

/* Real and estimated L/100km of a record; false when not computable
 * (real: span not closed or under TANK_REAL_MIN_KM). Real uses km_user
 * when given, est the board's km. A fill to full with km_user also has a
 * real figure when the previous full was never recorded: the rider vouches
 * for the km since it, over this fill's litres alone. */
bool tank_rec_real_l100(const tank_fill_rec_t *r, float *out);
bool tank_rec_est_l100(const tank_fill_rec_t *r, float *out);

/* baseline_l_per_100km: see TANK_BLEND_KM. */
void tank_view(const tank_state_t *t, float k_lph_per_unit, float baseline_l_per_100km,
               tank_view_t *out);
