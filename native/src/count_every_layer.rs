// Pull each observation from the live host separately: even a provider's
// terminating sample and each failed minimum-Y check are observable.
const START: i32 = 0;
const SAMPLE: i32 = 1;
const DRAW_X: i32 = 2;
const DRAW_Z: i32 = 3;
const HEIGHT: i32 = 4;
const TOP: i32 = 5;
const MIN_Y: i32 = 6;
const BELOW: i32 = 7;
const EMIT: i32 = 8;
const DONE: i32 = 9;
const EMPTY: i32 = 0;
const SOLID: i32 = 1;
const BEDROCK: i32 = 2;

const PHASE: usize = 0;
const X: usize = 1;
const Y: usize = 2;
const Z: usize = 3;
const LAYER: usize = 4;
const ATTEMPT: usize = 5;
const ANY: usize = 6;
const FLOORS: usize = 7;
const ABOVE: usize = 8;
const LEN: usize = 9;

// Layout and reply semantics shared with NativeCountEveryLayer:
// DRAW replies carry the RNG result and the current origin axis; TOP
// and BELOW carry the exact empty/solid/bedrock categorisation. BELOW
// also carries the mutable probe's Y after the completed host read.
fn step(s: &mut [i32; LEN], reply: i32, origin_axis: i32) -> i32 {
    let next = match s[PHASE] {
        START => SAMPLE,
        SAMPLE => {
            if s[ATTEMPT] < reply {
                DRAW_X
            } else if s[ANY] != 0 {
                s[LAYER] = s[LAYER].wrapping_add(1);
                s[ATTEMPT] = 0;
                s[ANY] = 0;
                SAMPLE
            } else {
                DONE
            }
        }
        DRAW_X => {
            s[X] = origin_axis.wrapping_add(reply);
            DRAW_Z
        }
        DRAW_Z => {
            s[Z] = origin_axis.wrapping_add(reply);
            HEIGHT
        }
        HEIGHT => {
            s[Y] = reply;
            s[FLOORS] = 0;
            TOP
        }
        TOP => {
            if !(EMPTY..=BEDROCK).contains(&reply) {
                return -1;
            }
            s[ABOVE] = reply;
            MIN_Y
        }
        MIN_Y => {
            if s[Y] < reply.wrapping_add(1) {
                s[ATTEMPT] = s[ATTEMPT].wrapping_add(1);
                SAMPLE
            } else {
                s[Y] = s[Y].wrapping_sub(1);
                BELOW
            }
        }
        BELOW => {
            if !(EMPTY..=BEDROCK).contains(&reply) {
                return -1;
            }
            if reply == SOLID && s[ABOVE] == EMPTY {
                if s[FLOORS] == s[LAYER] {
                    s[Y] = origin_axis.wrapping_add(1);
                    // Even a candidate numerically equal to the sentinel
                    // must not reach the downstream consumer.
                    if s[Y] == i32::MAX {
                        s[ATTEMPT] = s[ATTEMPT].wrapping_add(1);
                        SAMPLE
                    } else {
                        EMIT
                    }
                } else {
                    s[FLOORS] = s[FLOORS].wrapping_add(1);
                    s[ABOVE] = reply;
                    MIN_Y
                }
            } else {
                s[ABOVE] = reply;
                MIN_Y
            }
        }
        EMIT => {
            s[ANY] = 1;
            s[ATTEMPT] = s[ATTEMPT].wrapping_add(1);
            SAMPLE
        }
        DONE => DONE,
        _ => return -1,
    };
    s[PHASE] = next;
    next
}

/// # Safety
/// `state` is an exclusively writable array of nine aligned i32s
/// during this synchronous call. No reference is retained.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_count_every_layer_step_v1(
    state: *mut [i32; LEN], reply: i32, origin_axis: i32,
) -> i32 {
    if state.is_null() {
        return -1;
    }
    step(unsafe { &mut *state }, reply, origin_axis)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn feed(s: &mut [i32; LEN], pairs: &[(i32, i32)], expect: &[i32]) {
        assert_eq!(pairs.len(), expect.len());
        for (&(reply, origin), &op) in pairs.iter().zip(expect) {
            assert_eq!(step(s, reply, origin), op, "state={s:?}");
        }
    }

    #[test]
    fn count_every_layer_requests_live_operations_and_terminating_samples() {
        let mut s = [0; LEN];
        feed(&mut s, &[(0,0),(1,0),(1,-16),(0,12),(9,0),(EMPTY,0),(0,0),(SOLID,8)],
             &[SAMPLE,DRAW_X,DRAW_Z,HEIGHT,TOP,MIN_Y,BELOW,EMIT]);
        assert_eq!((s[X], s[Y], s[Z]), (-15,9,12));
        // One candidate makes layer one possible. The final sample is
        // independent; zero on layer one finishes with no extra draws.
        feed(&mut s, &[(0,0),(1,0),(0,0)], &[SAMPLE,SAMPLE,DONE]);
        assert_eq!(s[LAYER], 1);
    }

    #[test]
    fn count_every_layer_excludes_bedrock_tracks_ordinal_and_rechecks_minimum() {
        let mut s = [0; LEN];
        s[PHASE] = HEIGHT;
        s[LAYER] = 1;
        feed(&mut s, &[(9,0),(EMPTY,0),(0,0),(BEDROCK,0),(0,0),(EMPTY,0),(0,0),(SOLID,0),
                      (0,0),(EMPTY,0),(0,0),(SOLID,4)],
             &[TOP,MIN_Y,BELOW,MIN_Y,BELOW,MIN_Y,BELOW,MIN_Y,BELOW,MIN_Y,BELOW,EMIT]);
        assert_eq!(s[Y], 5);
        assert_eq!(s[FLOORS], 1);
        s[PHASE] = MIN_Y;
        assert_eq!(step(&mut s, 5, 0), SAMPLE);
    }

    #[test]
    fn count_every_layer_matches_coordinate_wrap_and_max_sentinel() {
        let mut s = [0; LEN];
        s[PHASE] = DRAW_X;
        feed(&mut s, &[(1,i32::MAX),(0,0),(i32::MAX,0),(EMPTY,0),(0,0),(SOLID,i32::MAX - 1)],
             &[DRAW_Z,HEIGHT,TOP,MIN_Y,BELOW,SAMPLE]);
        assert_eq!(s[X], i32::MIN);
        assert_eq!(s[ANY], 0);
        s[PHASE] = BELOW;
        assert_eq!(step(&mut s, 77, 0), -1);
    }
}
