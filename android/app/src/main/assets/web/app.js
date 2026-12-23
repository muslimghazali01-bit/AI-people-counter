(function () {
    "use strict";

    let hourlyChart = null;
    let saveTimer = null;
    let userDragging = false;
    const isAdmin = document.body.dataset.isAdmin === "true";

    const els = {
        occupancyCard: document.getElementById("occupancyCard"),
        cntOccupancy: document.getElementById("cntOccupancy"),
        occupancySub: document.getElementById("occupancySub"),
        cntMasuk: document.getElementById("cntMasuk"),
        cntKeluar: document.getElementById("cntKeluar"),
        cntTotal: document.getElementById("cntTotal"),
        pctMasuk: document.getElementById("pctMasuk"),
        pctKeluar: document.getElementById("pctKeluar"),
        statusBackend: document.getElementById("statusBackend"),
        statusFps: document.getElementById("statusFps"),
        statusActive: document.getElementById("statusActive"),
        camStatusText: document.getElementById("camStatusText"),
        todayDateLabel: document.getElementById("todayDateLabel"),
        chartDateLabel: document.getElementById("chartDateLabel"),
        recentList: document.getElementById("recentList"),
        orientationSelect: document.getElementById("orientationSelect"),
        linePosSlider: document.getElementById("linePosSlider"),
        linePosVal: document.getElementById("linePosVal"),
        roiTopSlider: document.getElementById("roiTopSlider"),
        roiTopVal: document.getElementById("roiTopVal"),
        roiBottomSlider: document.getElementById("roiBottomSlider"),
        roiBottomVal: document.getElementById("roiBottomVal"),
        roiLeftSlider: document.getElementById("roiLeftSlider"),
        roiLeftVal: document.getElementById("roiLeftVal"),
        roiRightSlider: document.getElementById("roiRightSlider"),
        roiRightVal: document.getElementById("roiRightVal"),
        confSlider: document.getElementById("confSlider"),
        confVal: document.getElementById("confVal"),
        maxCapInput: document.getElementById("maxCapInput"),
        toggleInvert: document.getElementById("toggleInvert"),
        toggleBoxes: document.getElementById("toggleBoxes"),
        toggleRoi: document.getElementById("toggleRoi"),
        saveToast: document.getElementById("saveToast"),
        resetModal: document.getElementById("resetModal"),
        openResetModalBtn: document.getElementById("openResetModalBtn"),
        cancelResetBtn: document.getElementById("cancelResetBtn"),
        confirmResetBtn: document.getElementById("confirmResetBtn"),
    };

    function initChart() {
        if (typeof Chart === "undefined") return;
        const ctx = document.getElementById("hourlyChart").getContext("2d");
        hourlyChart = new Chart(ctx, {
            type: "bar",
            data: {
                labels: [],
                datasets: [
                    { label: "Masuk", data: [], backgroundColor: "rgba(34, 197, 94, 0.85)", borderRadius: 4 },
                    { label: "Keluar", data: [], backgroundColor: "rgba(245, 158, 11, 0.85)", borderRadius: 4 },
                ],
            },
            options: {
                responsive: true,
                maintainAspectRatio: false,
                interaction: { mode: "index", intersect: false },
                plugins: { legend: { labels: { color: "#cbd5e1", font: { size: 12 } } } },
                scales: {
                    x: { ticks: { color: "#94a3b8", maxTicksLimit: 12 }, grid: { color: "rgba(148, 163, 184, 0.08)" } },
                    y: { beginAtZero: true, ticks: { color: "#94a3b8", precision: 0 }, grid: { color: "rgba(148, 163, 184, 0.1)" } },
                },
            },
        });
    }

    function pct(v, t) { return !t ? "0%" : Math.round((v / t) * 100) + "%"; }

    function renderRecent(events) {
        if (!events || events.length === 0) {
            els.recentList.innerHTML = '<li class="event-item"><span class="muted-time">Belum ada pergerakan dikira hari ini.</span></li>';
            return;
        }
        els.recentList.innerHTML = events.map((ev) => {
            const t = (ev.timestamp || "").slice(11, 19) || ev.timestamp;
            const c = Math.round((ev.confidence || 0) * 100);
            const isMasuk = ev.direction === "Masuk";
            const cls = isMasuk ? "tag tag-masuk" : "tag tag-keluar";
            const icon = isMasuk ? "↘ Masuk" : "↗ Keluar";
            return `<li class="event-item"><span class="${cls}">${icon}</span><span class="muted-time">${c}% AI • ${t}</span></li>`;
        }).join("");
    }

    function syncSlidersFromServer(s) {
        if (!isAdmin || !s || userDragging) return;
        els.orientationSelect.value = s.line_orientation || "horizontal";
        els.linePosSlider.value = s.line_pos_pct;
        els.linePosVal.textContent = s.line_pos_pct + "%";
        els.roiTopSlider.value = s.roi_top_pct;
        els.roiTopVal.textContent = s.roi_top_pct + "%";
        els.roiBottomSlider.value = s.roi_bottom_pct;
        els.roiBottomVal.textContent = s.roi_bottom_pct + "%";
        els.roiLeftSlider.value = s.roi_left_pct;
        els.roiLeftVal.textContent = s.roi_left_pct + "%";
        els.roiRightSlider.value = s.roi_right_pct;
        els.roiRightVal.textContent = s.roi_right_pct + "%";
        const confPct = Math.round((s.confidence_threshold || 0.45) * 100);
        els.confSlider.value = confPct;
        els.confVal.textContent = confPct + "%";
        if (document.activeElement !== els.maxCapInput) {
            els.maxCapInput.value = s.max_capacity || 0;
        }
        els.toggleInvert.checked = !!s.invert_direction;
        els.toggleBoxes.checked = !!s.show_boxes;
        els.toggleRoi.checked = !!s.show_roi;
    }

    async function refreshDashboard() {
        try {
            const resp = await fetch("/api/dashboard", { credentials: "same-origin" });
            if (resp.status === 401) { window.location.href = "/login"; return; }
            if (!resp.ok) return;
            const data = await resp.json();

            const c = data.counts || {};
            const masuk = c["Masuk"] || 0;
            const keluar = c["Keluar"] || 0;
            const occupancy = c.occupancy ?? Math.max(0, masuk - keluar);
            const total = c.total || 0;
            const maxCap = (data.settings && data.settings.max_capacity) || 0;

            els.cntOccupancy.textContent = occupancy;
            els.cntMasuk.textContent = masuk;
            els.cntKeluar.textContent = keluar;
            els.cntTotal.textContent = total;
            els.pctMasuk.textContent = `${pct(masuk, total)} daripada jumlah laluan`;
            els.pctKeluar.textContent = `${pct(keluar, total)} daripada jumlah laluan`;

            if (maxCap > 0) {
                const capPct = Math.round((occupancy / maxCap) * 100);
                els.occupancySub.textContent = `${occupancy} / ${maxCap} (${capPct}% kapasiti)`;
                els.occupancyCard.classList.toggle("capacity-alert", occupancy >= maxCap);
            } else {
                els.occupancySub.textContent = "Masuk − Keluar (semasa)";
                els.occupancyCard.classList.remove("capacity-alert");
            }

            const st = data.status || {};
            els.statusBackend.textContent = st.backend || "TFLite INT8";
            els.statusFps.textContent = (st.fps ?? 0).toFixed(1);
            els.statusActive.textContent = st.active_people ?? 0;
            els.camStatusText.textContent = st.camera_connected
                ? `Kamera Aktif (${st.resolution}) • ${st.active_people ?? 0} orang dalam skrin`
                : "Kamera sedang dimulakan...";

            if (data.hourly && hourlyChart) {
                els.todayDateLabel.textContent = `Tarikh: ${data.hourly.date}`;
                els.chartDateLabel.textContent = `${data.hourly.date} (00:00 – 23:00)`;
                hourlyChart.data.labels = data.hourly.labels;
                hourlyChart.data.datasets[0].data = data.hourly.series["Masuk"] || [];
                hourlyChart.data.datasets[1].data = data.hourly.series["Keluar"] || [];
                hourlyChart.update("none");
            }
            renderRecent(data.recent);
            syncSlidersFromServer(data.settings);
        } catch (e) {
            console.warn("Gagal kemas kini:", e);
        }
    }

    function showToast(msg) {
        if (!els.saveToast) return;
        els.saveToast.textContent = msg;
        setTimeout(() => { if (els.saveToast.textContent === msg) els.saveToast.textContent = ""; }, 2400);
    }

    function scheduleSettingsSave() {
        if (!isAdmin) return;
        clearTimeout(saveTimer);
        saveTimer = setTimeout(async () => {
            const payload = {
                line_orientation: els.orientationSelect.value,
                line_pos_pct: parseInt(els.linePosSlider.value, 10),
                roi_top_pct: parseInt(els.roiTopSlider.value, 10),
                roi_bottom_pct: parseInt(els.roiBottomSlider.value, 10),
                roi_left_pct: parseInt(els.roiLeftSlider.value, 10),
                roi_right_pct: parseInt(els.roiRightSlider.value, 10),
                confidence_threshold: parseInt(els.confSlider.value, 10) / 100.0,
                max_capacity: parseInt(els.maxCapInput.value, 10) || 0,
                invert_direction: els.toggleInvert.checked,
                show_boxes: els.toggleBoxes.checked,
                show_roi: els.toggleRoi.checked,
            };
            try {
                const resp = await fetch("/api/settings", {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    credentials: "same-origin",
                    body: JSON.stringify(payload),
                });
                if (resp.ok) {
                    const body = await resp.json();
                    userDragging = false;
                    syncSlidersFromServer(body.settings);
                    showToast("✓ Tetapan kalibrasi disegerakkan ke fon.");
                }
            } finally {
                userDragging = false;
            }
        }, 180);
    }

    function bindControls() {
        if (!isAdmin) return;
        const sliders = [
            els.linePosSlider, els.roiTopSlider, els.roiBottomSlider,
            els.roiLeftSlider, els.roiRightSlider, els.confSlider
        ];
        sliders.forEach((s) => s.addEventListener("pointerdown", () => { userDragging = true; }));

        els.orientationSelect.addEventListener("change", scheduleSettingsSave);
        els.linePosSlider.addEventListener("input", () => { els.linePosVal.textContent = els.linePosSlider.value + "%"; scheduleSettingsSave(); });
        els.roiTopSlider.addEventListener("input", () => { els.roiTopVal.textContent = els.roiTopSlider.value + "%"; scheduleSettingsSave(); });
        els.roiBottomSlider.addEventListener("input", () => { els.roiBottomVal.textContent = els.roiBottomSlider.value + "%"; scheduleSettingsSave(); });
        els.roiLeftSlider.addEventListener("input", () => { els.roiLeftVal.textContent = els.roiLeftSlider.value + "%"; scheduleSettingsSave(); });
        els.roiRightSlider.addEventListener("input", () => { els.roiRightVal.textContent = els.roiRightSlider.value + "%"; scheduleSettingsSave(); });
        els.confSlider.addEventListener("input", () => { els.confVal.textContent = els.confSlider.value + "%"; scheduleSettingsSave(); });
        els.maxCapInput.addEventListener("change", scheduleSettingsSave);
        els.toggleInvert.addEventListener("change", scheduleSettingsSave);
        els.toggleBoxes.addEventListener("change", scheduleSettingsSave);
        els.toggleRoi.addEventListener("change", scheduleSettingsSave);

        els.openResetModalBtn.addEventListener("click", () => els.resetModal.classList.add("open"));
        els.cancelResetBtn.addEventListener("click", () => els.resetModal.classList.remove("open"));
        els.resetModal.addEventListener("click", (e) => { if (e.target === els.resetModal) els.resetModal.classList.remove("open"); });
        els.confirmResetBtn.addEventListener("click", async () => {
            els.confirmResetBtn.disabled = true;
            try {
                const resp = await fetch("/api/reset", { method: "POST", credentials: "same-origin" });
                if (resp.ok) {
                    els.resetModal.classList.remove("open");
                    showToast("✓ Semua kiraan telah di-reset.");
                    await refreshDashboard();
                }
            } finally {
                els.confirmResetBtn.disabled = false;
            }
        });
    }

    initChart();
    bindControls();
    refreshDashboard();
    setInterval(refreshDashboard, 1500);
})();
