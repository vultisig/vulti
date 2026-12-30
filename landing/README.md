# Vulti landing page

Run `sh landing/build.sh` with Blood (tested with 0.0.22) and Node.js (tested with 24).
Commit the generated `site/index.html` and `site/landing.wasm` alongside source edits.
GitHub Pages publishes the static site and replaces the release span at deploy time.

- `hero/main.blood` assembles the page from `parts/` and draws the hero.
- `hero/diagrams.blood` draws the agent, sync and setup illustrations. `site/diagrams.js` and `site/diagrams.css` animate them locally with sample data.
- `src/main.blood` provides the orbit angles, radii and entrance timing.
- `render.mjs` uses the compiled module to position the static first frame.
- `site/orbit.js` runs the browser animation. Styles live in `site/orbit.css` and the header fragment.

Preview with `python3 -m http.server 8264 --bind 127.0.0.1 --directory site`.
Opening the HTML directly from disk can prevent the browser from loading WebAssembly.

## Live screens

`hero/screens.blood` builds the five captions. The landing module supplies the
orbit geometry and scroll easing. `site/orbit.js` creates a single inline demo
when the walkthrough enters view after scrolling or following an anchor.
Run `cd landing && node test.mjs` from the repository root after a build.

`site/demo/` is based on `vulti-blood/web-demo/page` (dc780b5b, build b10de1d3),
including its notices. The guide sends real input to the app. Its worker keeps
a bounded set of drawing commands for the sample screens in memory. The Blood
scroll curve selects the neighboring screens and the renderer draws them at
the current device scale. Scroll changes never recreate a session.

Try it leaves the guide. For an earlier chapter it re-creates the sample state
before handing over control, so the app may take a moment to open. Live input
is never recorded in the scroll cache. Offscreen automatic sessions expire
after 20 seconds. Reduced motion leaves the app under manual control.
