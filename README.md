# Bot-Defense Lab

I built this Spring Boot app to put two bot checks (`image_click` and `cursor_motion`) behind a Flagsmith `bot_check` feature flag and compare them in an A/B experiment using simulated traffic. I started it for the Toggle Wars hackathon, missed the submission deadline, and kept it as a finished experiment repo.

## Screenshots

![Landing page](docs/screenshots/landing.png)
Landing page introducing the two checks and sending visitors into the test.

![Image check](docs/screenshots/image-check.png)
Image check showing nine shuffled SVG tiles served by slot index.

![Cursor check](docs/screenshots/cursor-check.png)
Passive cursor-motion check that scores pointer events before Continue is clicked.

![Blocked page](docs/screenshots/blocked.png)
Blocked outcome shown when a visitor fails their single allowed attempt.

## How it works

A visitor moves from `/` to `/check`, where the app assigns a `visitor_id` cookie and queries Flagsmith with that ID as the identity. Each visitor gets one attempt before `/check` locks and redirects to `/thanks` or `/blocked`, and Flagsmith receives up to five events per visitor (`check_started`, `check_passed`, `check_failed`, `thank_you_reached`, `correct_decision`). The primary metric is the `correct_decision` rate, which is only knowable here because the simulation labels who is a bot.

For `image_click`, the server shuffles nine local SVG tiles (three cats, three cars, three trees) and serves them by slot index `/check/tile/{slot}` so filenames do not leak categories. A visitor passes only if they select all three tiles matching the prompt. For `cursor_motion`, the browser records passive pointer events and sends them to a rule-based scorer that checks speed variation, path curvature, and pauses with no ML. Anyone scoring 60 or higher passes.

## Simulation

The Playwright runner in `simulation/` opens a fresh browser context per visitor and runs 300 visits with seed `42` in a 50% human, 30% dumb bot, 20% smart bot mix. I fixed all simulation parameters, the score threshold, and the seed before the first run and never tuned them afterward. Ground-truth `data-answer` attributes render only under the `sim` profile, and `sim_actor` is read in one logging method without ever affecting pass/fail decisions.

| Actor | Image check behaviour | Cursor check behaviour |
| --- | --- | --- |
| Human | Reads target tiles with an 8% slip rate | Cubic Bezier curve, ease-in-out, jitter, pauses |
| Dumb bot | Clicks 3 random tiles | Straight 14-step line at fixed 20 ms intervals |
| Smart bot | Reads target tiles with 0% error | Quadratic Bezier arc, sine wobble, one 65 ms pause |

## Running it

Set `FLAGSMITH_SERVER_KEY` in your environment, start the app with `dev,sim`, then run the simulation (Playwright downloads Chromium automatically on the first run):

```sh
export FLAGSMITH_SERVER_KEY=your_server_key
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev,sim
cd simulation && mvn compile exec:java -Dexec.args=300
```

## Results and limitations

Dry run (300 visits, seed 42, before Flagsmith events were wired, local log only):

| flag | visits | human pass | bots blocked | correct decisions |
| --- | --- | --- | --- | --- |
| cursor_motion | 149 | 75/75 (100.0%) | 45/74 (60.8%) | 120/149 (80.5%) |
| image_click | 151 | 67/75 (89.3%) | 45/76 (59.2%) | 112/151 (74.2%) |

Every dumb bot was blocked on both checks and no smart bot was blocked on either. The gap in correct decisions comes from the 5-10% human error rate I picked for the image check (8% in code), so the winner depends on my assumptions.

Final experiment run (Flagsmith):

| flag | visits | human pass | bots blocked | correct decisions |
| --- | --- | --- | --- | --- |
| cursor_motion | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] |
| image_click | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] | [FILL AFTER FINAL RUN] |

Flagsmith-reported result: [FILL AFTER FINAL RUN]

Limitations:
- The smart bot reads `data-answer` from the page, so its win on `image_click` is assumed rather than earned with vision.
- The cursor scorer and the simulated humans share an author, which biases the test toward the signals I encoded.
- Simulated delays are scaled down, so logged `durationMs` values are not realistic human timings.
- Keyboard, tap-only touch, and assistive-technology users are blocked by the cursor check.
- Automated bots can bypass the cursor check by replaying recorded human pointer traces.

Stack: Java 21, Spring Boot 4.2, Thymeleaf, Flagsmith Java SDK, Playwright, Maven, Docker.
