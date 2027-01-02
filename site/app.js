(() => {
  const root = document.documentElement;
  const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  // 1. Theme toggle (dark-first brand default, synced across desktop header & mobile menu)
  const themeBtns = Array.from(document.querySelectorAll("[data-theme-toggle]"));
  const metaTheme = document.querySelector('meta[name="theme-color"]');
  const savedTheme = (() => {
    try { return localStorage.getItem("tone-theme"); } catch { return null; }
  })();

  function applyTheme(theme) {
    root.setAttribute("data-theme", theme);
    if (metaTheme) metaTheme.setAttribute("content", theme === "light" ? "#f4f7fa" : "#0c131d");
    const isLight = theme === "light";
    themeBtns.forEach((btn) => {
      btn.setAttribute("aria-pressed", String(isLight));
      const moon = btn.querySelector("[data-icon-moon]");
      const sun = btn.querySelector("[data-icon-sun]");
      const label = btn.querySelector("[data-theme-label]");
      if (moon) moon.style.display = isLight ? "block" : "none";
      if (sun) sun.style.display = isLight ? "none" : "block";
      if (label) {
        const nextText = isLight ? btn.dataset.labelToDark : btn.dataset.labelToLight;
        if (nextText) label.textContent = nextText;
      }
    });
  }

  applyTheme(savedTheme === "light" ? "light" : "dark");
  themeBtns.forEach((btn) => {
    btn.addEventListener("click", () => {
      const next = root.getAttribute("data-theme") === "light" ? "dark" : "light";
      applyTheme(next);
      try { localStorage.setItem("tone-theme", next); } catch { /* ignore */ }
    });
  });

  // 2. Interactive 4-Channel Sliding-Pill Switcher
  const channelTabsWrap = document.getElementById("channelTabs");
  const channelIndicator = document.getElementById("channelIndicator");
  const channelPanel = document.getElementById("channelPanel");
  const channelDataEl = document.getElementById("channelData");

  if (channelTabsWrap && channelPanel && channelDataEl) {
    let channels = {};
    try { channels = JSON.parse(channelDataEl.textContent || "{}"); } catch { channels = {}; }
    const tabs = Array.from(channelTabsWrap.querySelectorAll('[role="tab"]'));
    let activeKey = tabs[0]?.dataset.channel || "tailscale";
    let switchTimer = 0;

    function moveIndicator(tab) {
      if (!channelIndicator || !tab) return;
      const w = tab.offsetWidth;
      const h = tab.offsetHeight;
      const x = tab.offsetLeft;
      const y = tab.offsetTop;
      channelIndicator.style.width = `${w}px`;
      channelIndicator.style.height = `${h}px`;
      channelIndicator.style.transform = `translate3d(${x}px, ${y}px, 0)`;
      channelIndicator.style.opacity = "1";
    }

    function renderChannel(key, animate) {
      const item = channels[key];
      if (!item) return;
      activeKey = key;
      tabs.forEach((t) => {
        const selected = t.dataset.channel === key;
        t.setAttribute("aria-selected", String(selected));
        t.tabIndex = selected ? 0 : -1;
        if (selected) {
          if (t.id) channelPanel.setAttribute("aria-labelledby", t.id);
          moveIndicator(t);
        }
      });

      const applyContent = () => {
        const titleEl = channelPanel.querySelector("[data-ch-title]");
        const badgeEl = channelPanel.querySelector("[data-ch-badge]");
        const descEl = channelPanel.querySelector("[data-ch-desc]");
        const m1 = channelPanel.querySelector("[data-ch-m1]");
        const m2 = channelPanel.querySelector("[data-ch-m2]");
        const m3 = channelPanel.querySelector("[data-ch-m3]");
        const m4 = channelPanel.querySelector("[data-ch-m4]");
        if (titleEl) titleEl.textContent = item.title;
        if (badgeEl) {
          badgeEl.textContent = item.badge;
          badgeEl.className = item.warn ? "tag tag-warn" : "tag";
        }
        if (descEl) descEl.textContent = item.desc;
        if (m1) m1.textContent = item.latency;
        if (m2) m2.textContent = item.setup;
        if (m3) m3.textContent = item.encryption;
        if (m4) m4.textContent = item.bestFor;
      };

      window.clearTimeout(switchTimer);
      if (!animate || reducedMotion) {
        channelPanel.classList.remove("is-switching");
        applyContent();
        return;
      }
      channelPanel.classList.add("is-switching");
      switchTimer = window.setTimeout(() => {
        applyContent();
        channelPanel.classList.remove("is-switching");
      }, 95);
    }

    tabs.forEach((tab, idx) => {
      tab.addEventListener("click", () => renderChannel(tab.dataset.channel, true));
      tab.addEventListener("keydown", (e) => {
        if (e.key === "ArrowRight" || e.key === "ArrowDown") {
          e.preventDefault();
          const next = tabs[(idx + 1) % tabs.length];
          next.focus();
          renderChannel(next.dataset.channel, true);
        } else if (e.key === "ArrowLeft" || e.key === "ArrowUp") {
          e.preventDefault();
          const prev = tabs[(idx - 1 + tabs.length) % tabs.length];
          prev.focus();
          renderChannel(prev.dataset.channel, true);
        } else if (e.key === "Home") {
          e.preventDefault();
          tabs[0].focus();
          renderChannel(tabs[0].dataset.channel, true);
        } else if (e.key === "End") {
          e.preventDefault();
          tabs[tabs.length - 1].focus();
          renderChannel(tabs[tabs.length - 1].dataset.channel, true);
        }
      });
    });

    renderChannel(activeKey, false);
    if (typeof ResizeObserver !== "undefined") {
      new ResizeObserver(() => {
        const cur = tabs.find((t) => t.dataset.channel === activeKey);
        if (cur) moveIndicator(cur);
      }).observe(channelTabsWrap);
    }
  }

  // 3. Interactive 4-Screen App Showcase
  const screenTabsWrap = document.getElementById("screenTabs");
  const showcasePanel = document.getElementById("showcasePanel");
  const phoneImg = document.getElementById("showcaseImg");

  if (screenTabsWrap && phoneImg) {
    const sTabs = Array.from(screenTabsWrap.querySelectorAll('[role="tab"]'));
    let imgTimer = 0;

    function selectScreen(tab, animate) {
      const src = tab.dataset.src;
      const alt = tab.dataset.alt || "";
      if (!src) return;
      sTabs.forEach((t) => {
        const active = t === tab;
        t.setAttribute("aria-selected", String(active));
        t.tabIndex = active ? 0 : -1;
      });
      if (showcasePanel && tab.id) showcasePanel.setAttribute("aria-labelledby", tab.id);
      if (phoneImg.getAttribute("src") === src) return;
      window.clearTimeout(imgTimer);
      if (!animate || reducedMotion) {
        phoneImg.src = src;
        phoneImg.alt = alt;
        return;
      }
      phoneImg.classList.add("is-switching");
      imgTimer = window.setTimeout(() => {
        phoneImg.src = src;
        phoneImg.alt = alt;
        phoneImg.classList.remove("is-switching");
      }, 110);
    }

    sTabs.forEach((tab, idx) => {
      tab.tabIndex = idx === 0 ? 0 : -1;
      tab.addEventListener("click", () => selectScreen(tab, true));
      tab.addEventListener("keydown", (e) => {
        if (e.key === "ArrowDown" || e.key === "ArrowRight") {
          e.preventDefault();
          const next = sTabs[(idx + 1) % sTabs.length];
          next.focus();
          selectScreen(next, true);
        } else if (e.key === "ArrowUp" || e.key === "ArrowLeft") {
          e.preventDefault();
          const prev = sTabs[(idx - 1 + sTabs.length) % sTabs.length];
          prev.focus();
          selectScreen(prev, true);
        } else if (e.key === "Home") {
          e.preventDefault();
          sTabs[0].focus();
          selectScreen(sTabs[0], true);
        } else if (e.key === "End") {
          e.preventDefault();
          sTabs[sTabs.length - 1].focus();
          selectScreen(sTabs[sTabs.length - 1], true);
        }
      });
    });
  }

  // 4. Subtle progressive scroll reveal
  if (!reducedMotion && "IntersectionObserver" in window) {
    document.body.classList.add("js-reveal");
    const revealEls = document.querySelectorAll("[data-reveal]");
    const io = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            entry.target.classList.add("is-visible");
            io.unobserve(entry.target);
          }
        });
      },
      { rootMargin: "0px 0px -6% 0px", threshold: 0.08 }
    );
    revealEls.forEach((el) => io.observe(el));
  }

  // 5. One-click copy for AI-agent setup prompt (with clipboard fallback & live-region status)
  const copyPromptBtn = document.getElementById("copyAgentPrompt");
  const promptTextEl = document.getElementById("agentPromptText");
  const copyStatusEl = document.getElementById("copyPromptStatus");

  if (copyPromptBtn && promptTextEl) {
    let resetTimer = 0;
    const labelEl = copyPromptBtn.querySelector("[data-copy-label]");
    const iconCopy = copyPromptBtn.querySelector("[data-icon-copy]");
    const iconCheck = copyPromptBtn.querySelector("[data-icon-check]");
    const defaultLabel = labelEl ? labelEl.textContent : copyPromptBtn.textContent;
    const copiedLabel = copyPromptBtn.dataset.copiedLabel || "Copied!";

    async function copyText(text) {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
        return;
      }
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.setAttribute("readonly", "");
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      document.execCommand("copy");
      document.body.removeChild(ta);
    }

    copyPromptBtn.addEventListener("click", async () => {
      const text = (promptTextEl.textContent || "").trim();
      if (!text) return;
      try {
        await copyText(text);
        copyPromptBtn.setAttribute("data-copied", "true");
        if (labelEl) labelEl.textContent = copiedLabel;
        if (iconCopy) iconCopy.style.display = "none";
        if (iconCheck) iconCheck.style.display = "block";
        if (copyStatusEl) copyStatusEl.textContent = copiedLabel;
        window.clearTimeout(resetTimer);
        resetTimer = window.setTimeout(() => {
          copyPromptBtn.removeAttribute("data-copied");
          if (labelEl) labelEl.textContent = defaultLabel;
          if (iconCopy) iconCopy.style.display = "block";
          if (iconCheck) iconCheck.style.display = "none";
          if (copyStatusEl) copyStatusEl.textContent = "";
        }, 2600);
      } catch {
        const preview = copyPromptBtn.closest(".agent-callout")?.querySelector(".prompt-preview");
        if (preview) preview.open = true;
      }
    });
  }

  // 6. Accessible mobile navigation popover (< 1040px)
  const menuBtn = document.getElementById("menuToggle");
  const mobileNav = document.getElementById("mobileNav");

  if (menuBtn && mobileNav) {
    const iconMenu = menuBtn.querySelector("[data-icon-menu]");
    const iconClose = menuBtn.querySelector("[data-icon-close]");
    const desktopMq = window.matchMedia("(min-width: 1040px)");

    function setMenuOpen(open, restoreFocus) {
      mobileNav.classList.toggle("is-open", open);
      mobileNav.inert = !open;
      menuBtn.setAttribute("aria-expanded", String(open));
      if (iconMenu) iconMenu.style.display = open ? "none" : "block";
      if (iconClose) iconClose.style.display = open ? "block" : "none";
      if (!open && restoreFocus) menuBtn.focus();
    }

    setMenuOpen(false, false);

    menuBtn.addEventListener("click", () => {
      const next = menuBtn.getAttribute("aria-expanded") !== "true";
      setMenuOpen(next, false);
    });

    mobileNav.querySelectorAll("a").forEach((link) => {
      link.addEventListener("click", () => setMenuOpen(false, false));
    });

    document.addEventListener("click", (e) => {
      if (menuBtn.getAttribute("aria-expanded") !== "true") return;
      const header = menuBtn.closest(".site-header");
      if (header && !header.contains(e.target)) setMenuOpen(false, false);
    });

    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && menuBtn.getAttribute("aria-expanded") === "true") {
        setMenuOpen(false, true);
      }
    });

    desktopMq.addEventListener("change", (e) => {
      if (e.matches) setMenuOpen(false, false);
    });
  }
})();
