(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  // Pause decorative timers when the tab is hidden to avoid wasted CPU/battery.
  let tabHidden = document.hidden;
  const pendingFrame = [];
  // Decorative animation chains use this instead of setTimeout so they idle while hidden.
  const schedule = (fn, ms) => {
    if (tabHidden) {
      pendingFrame.push(fn);
      return;
    }
    setTimeout(() => {
      if (tabHidden) pendingFrame.push(fn);
      else fn();
    }, ms);
  };
  document.addEventListener("visibilitychange", () => {
    tabHidden = document.hidden;
    if (!tabHidden) {
      const queued = pendingFrame.splice(0);
      queued.forEach((fn) => fn());
    }
  });

  /* ───────────── Nav: scrolled state, mobile menu ───────────── */

  const nav = document.querySelector(".nav");
  const onScroll = () => nav.classList.toggle("scrolled", window.scrollY > 12);
  onScroll();
  window.addEventListener("scroll", onScroll, { passive: true });

  const burger = $("burger");
  const mobileMenu = $("mobileMenu");
  if (burger && mobileMenu) {
    const setMenu = (open) => {
      burger.setAttribute("aria-expanded", String(open));
      burger.setAttribute("aria-label", open ? "Close menu" : "Open menu");
      mobileMenu.hidden = !open;
    };
    burger.addEventListener("click", () => {
      setMenu(burger.getAttribute("aria-expanded") !== "true");
    });
    mobileMenu.querySelectorAll("a").forEach((link) => {
      link.addEventListener("click", () => setMenu(false));
    });
  }

  /* ───────────── Reveal on scroll ───────────── */

  const revealEls = document.querySelectorAll(".reveal");
  if ("IntersectionObserver" in window && !reducedMotion) {
    const io = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            entry.target.classList.add("in");
            io.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.12, rootMargin: "0px 0px -40px 0px" }
    );
    revealEls.forEach((el) => io.observe(el));
  } else {
    revealEls.forEach((el) => el.classList.add("in"));
  }

  /* ───────────── Count-up stats ───────────── */

  const counters = document.querySelectorAll("[data-count]");
  const runCounter = (el) => {
    const target = Number(el.dataset.count || 0);
    if (!target || reducedMotion) {
      el.textContent = String(target);
      return;
    }
    const start = performance.now();
    const duration = 900;
    const tick = (now) => {
      const t = Math.min(1, (now - start) / duration);
      const eased = 1 - Math.pow(1 - t, 3);
      el.textContent = String(Math.round(target * eased));
      if (t < 1) requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  };
  if ("IntersectionObserver" in window) {
    const co = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            runCounter(entry.target);
            co.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.6 }
    );
    counters.forEach((el) => co.observe(el));
  } else {
    counters.forEach(runCounter);
  }

  /* ───────────── Hero: rotating word ───────────── */

  const heroWord = $("heroWord");
  if (heroWord) {
    const words = ["typed.", "sent.", "answered.", "written."];
    if (reducedMotion) {
      heroWord.textContent = words[0];
    } else {
      let wordIndex = 0;
      let charIndex = words[0].length;
      let deleting = false;
      const step = () => {
        const word = words[wordIndex];
        if (!deleting) {
          charIndex += 1;
          heroWord.textContent = word.slice(0, charIndex);
          if (charIndex >= word.length) {
            deleting = true;
            schedule(step, 2200);
            return;
          }
          schedule(step, 95);
        } else {
          charIndex -= 1;
          heroWord.textContent = word.slice(0, charIndex);
          if (charIndex <= 0) {
            deleting = false;
            wordIndex = (wordIndex + 1) % words.length;
            schedule(step, 320);
            return;
          }
          schedule(step, 42);
        }
      };
      // Start after the first word has been on screen a moment.
      schedule(() => {
        deleting = true;
        step();
      }, 2600);
    }
  }

  /* ───────────── Hero: simulated dictation loop ───────────── */

  const heroTyped = $("heroTyped");
  const heroStat = $("heroStat");
  const pillTime = $("pillTime");
  const heroPhrase = "Q3 launch notes — let's ship Friday.";

  const wordCount = (text) => (text.trim() ? text.trim().split(/\s+/).length : 0);

  if (heroTyped) {
    if (reducedMotion) {
      heroTyped.textContent = heroPhrase;
      if (heroStat) heroStat.textContent = `${wordCount(heroPhrase)} words`;
    } else {
      let i = 0;
      let typing = true;
      const loop = () => {
        if (typing) {
          i += 1;
          heroTyped.textContent = heroPhrase.slice(0, i);
          if (heroStat) heroStat.textContent = `${wordCount(heroPhrase.slice(0, i))} words`;
          if (i >= heroPhrase.length) {
            typing = false;
            schedule(loop, 3200);
            return;
          }
          schedule(loop, 46 + Math.random() * 46);
        } else {
          i = 0;
          heroTyped.textContent = "";
          if (heroStat) heroStat.textContent = "0 words";
          typing = true;
          schedule(loop, 700);
        }
      };
      schedule(loop, 900);
    }
  }

  if (pillTime && !reducedMotion) {
    let seconds = 0;
    setInterval(() => {
      if (tabHidden) return;
      seconds = (seconds + 1) % 60;
      pillTime.textContent = `0:${String(seconds).padStart(2, "0")}`;
    }, 1000);
  }

  /* ───────────── Step 2: deterministic QR pattern ───────────── */

  const qrGrid = $("qrGrid");
  if (qrGrid) {
    const size = 11;
    let seed = 20261224;
    const rand = () => {
      seed = (seed * 1664525 + 1013904223) >>> 0;
      return seed / 4294967296;
    };
    const isFinder = (r, c) =>
      (r < 3 && c < 3) || (r < 3 && c >= size - 3) || (r >= size - 3 && c < 3);
    const frag = document.createDocumentFragment();
    for (let r = 0; r < size; r += 1) {
      for (let c = 0; c < size; c += 1) {
        const cell = document.createElement("i");
        if (isFinder(r, c)) {
          const lr = r < 3 ? r : r - (size - 3);
          const lc = c < 3 ? c : c - (size - 3);
          if (lr === 1 && lc === 1) cell.className = "on";
          else if (lr === 0 || lr === 2 || lc === 0 || lc === 2) cell.className = "finder";
          else cell.className = "on";
        } else if (rand() > 0.52) {
          cell.className = "on";
        }
        frag.appendChild(cell);
      }
    }
    qrGrid.appendChild(frag);
  }

  /* ───────────── Step 3: small typing loop ───────────── */

  const stepTyped = $("stepTyped");
  if (stepTyped && !reducedMotion) {
    const phrases = ["Thursday 3pm", "Friday 10am", "Monday 9am"];
    let p = 0;
    let i = phrases[0].length;
    let deleting = true;
    const step = () => {
      const text = phrases[p];
      if (deleting) {
        i -= 1;
        stepTyped.textContent = text.slice(0, i);
        if (i <= 0) {
          deleting = false;
          p = (p + 1) % phrases.length;
          schedule(step, 260);
          return;
        }
        schedule(step, 55);
      } else {
        i += 1;
        stepTyped.textContent = text.slice(0, i);
        if (i >= text.length) {
          deleting = true;
          schedule(step, 1800);
          return;
        }
        schedule(step, 95);
      }
    };
    schedule(step, 2600);
  }

  /* ───────────── Interactive hold-to-talk demo ───────────── */

  const talkBtn = $("talkBtn");
  const demoStage = document.querySelector(".demo-stage");
  const demoText = $("demoText");
  const demoWords = $("demoWords");
  const demoHint = $("demoHint");
  const demoMode = $("demoMode");
  const talkLabel = $("talkLabel");

  if (talkBtn && demoStage && demoText) {
    const sentences = [
      "Let's move the demo to Thursday at 3pm and send the invite to the whole team.",
      "Quick note — the new build is ready for review, I'll share the link after lunch.",
      "Remind me to follow up with Priya about the invoice tomorrow morning.",
      "Thanks for the quick turnaround, the draft looks great and I've approved it.",
    ];
    let sentenceIndex = 0;
    let recording = false;
    let startedAt = 0;
    let typeTimer = null;
    let deliverTimer = null;

    const stopTyping = () => {
      if (typeTimer) {
        clearInterval(typeTimer);
        typeTimer = null;
      }
      if (deliverTimer) {
        clearTimeout(deliverTimer);
        deliverTimer = null;
      }
    };

    const deliver = (durationMs) => {
      stopTyping();
      const sentence = sentences[sentenceIndex % sentences.length];
      sentenceIndex += 1;
      demoText.textContent = "";
      let i = 0;
      typeTimer = setInterval(() => {
        i += 1;
        demoText.textContent = sentence.slice(0, i);
        if (demoWords) demoWords.textContent = `${wordCount(sentence.slice(0, i))} words`;
        if (i >= sentence.length) {
          stopTyping();
          if (demoHint) {
            const secs = Math.max(0.6, durationMs / 1000).toFixed(1);
            demoHint.textContent = `Typed into focused window · ${secs}s`;
          }
          if (demoWords) demoWords.textContent = `${wordCount(sentence)} words`;
        }
      }, reducedMotion ? 0 : 24);
    };

    const startRecording = () => {
      if (recording) return;
      recording = true;
      startedAt = performance.now();
      stopTyping();
      demoStage.classList.add("is-live");
      talkBtn.classList.add("is-live", "is-down");
      talkBtn.setAttribute("aria-pressed", "true");
      if (talkLabel) talkLabel.textContent = "Listening…";
      if (demoMode) demoMode.textContent = "Recording";
      if (demoHint) demoHint.textContent = "Listening — release to type";
    };

    const stopRecording = () => {
      if (!recording) return;
      recording = false;
      const elapsed = performance.now() - startedAt;
      demoStage.classList.remove("is-live");
      talkBtn.classList.remove("is-live", "is-down");
      talkBtn.setAttribute("aria-pressed", "false");
      if (talkLabel) talkLabel.textContent = "Hold to talk";
      if (demoMode) demoMode.textContent = "Hold to talk";
      if (demoHint) demoHint.textContent = "Finishing…";
      // A short pause mimics finalisation before the text is delivered.
      deliverTimer = setTimeout(() => {
        deliverTimer = null;
        deliver(elapsed);
      }, reducedMotion ? 0 : 220);
    };

    talkBtn.addEventListener("pointerdown", (event) => {
      event.preventDefault();
      try {
        talkBtn.setPointerCapture(event.pointerId);
      } catch (_) { /* pointer capture is best-effort */ }
      startRecording();
    });
    talkBtn.addEventListener("pointerup", stopRecording);
    talkBtn.addEventListener("pointercancel", stopRecording);
    talkBtn.addEventListener("lostpointercapture", () => {
      if (recording) stopRecording();
    });
    // Keyboard activation (Enter / Space) fires click with detail 0.
    talkBtn.addEventListener("click", (event) => {
      if (event.detail === 0 && !recording) {
        startRecording();
        setTimeout(stopRecording, 900);
      }
    });
    talkBtn.addEventListener("contextmenu", (event) => event.preventDefault());
  }

  /* ───────────── FAQ: accordion behaviour ───────────── */

  const faqItems = document.querySelectorAll(".faq-item");
  faqItems.forEach((item) => {
    item.addEventListener("toggle", () => {
      if (!item.open) return;
      faqItems.forEach((other) => {
        if (other !== item) other.open = false;
      });
    });
  });

  /* ───────────── Live GitHub data (stars + release tag) ───────────── */

  const ghStars = $("ghStars");
  const releaseTag = $("releaseTag");

  const fetchJson = async (url) => {
    const response = await fetch(url, { headers: { Accept: "application/vnd.github+json" } });
    if (!response.ok) throw new Error(`GitHub ${response.status}`);
    return response.json();
  };

  fetchJson("https://api.github.com/repos/Ashiq3/voicebeam")
    .then((repo) => {
      if (ghStars && typeof repo.stargazers_count === "number" && repo.stargazers_count > 0) {
        ghStars.textContent = `${repo.stargazers_count} stars`;
      }
    })
    .catch(() => { /* keep the static fallback */ });

  fetchJson("https://api.github.com/repos/Ashiq3/voicebeam/releases/latest")
    .then((release) => {
      if (releaseTag && release.tag_name) releaseTag.textContent = release.tag_name;
    })
    .catch(() => { /* keep the static fallback */ });

  /* ───────────── Footer year ───────────── */

  const year = $("year");
  if (year) year.textContent = String(new Date().getFullYear());
})();
