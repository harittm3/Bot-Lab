(function () {
    const app = document.getElementById("check-app");
    if (!app) {
        return;
    }

    const checkType = app.dataset.checkType;
    const statusEl = document.getElementById("check-status");

    function showError(message) {
        if (statusEl) {
            statusEl.textContent = message;
        }
    }

    async function submitJson(url, payload, button) {
        if (button) {
            button.disabled = true;
        }
        showError("");
        try {
            const response = await fetch(url, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(payload)
            });
            const data = await response.json();
            if (!response.ok) {
                showError(data.error || "Verification failed.");
                if (button) {
                    button.disabled = false;
                }
                return;
            }
            if (data.redirectUrl) {
                window.location.href = data.redirectUrl;
            }
        } catch (err) {
            showError("Network error while verifying. Please try again.");
            if (button) {
                button.disabled = false;
            }
        }
    }

    if (checkType === "image_click") {
        const selectedSlots = new Set();
        const countEl = document.getElementById("selected-count");
        const tiles = document.querySelectorAll(".tile-btn");

        function updateSelectionCount() {
            if (countEl) {
                countEl.textContent = selectedSlots.size === 1
                    ? "1 tile selected"
                    : selectedSlots.size + " tiles selected";
            }
        }

        tiles.forEach((btn) => {
            btn.addEventListener("click", () => {
                const slot = Number(btn.dataset.slot);
                if (selectedSlots.has(slot)) {
                    selectedSlots.delete(slot);
                    btn.classList.remove("selected");
                    btn.setAttribute("aria-pressed", "false");
                } else {
                    selectedSlots.add(slot);
                    btn.classList.add("selected");
                    btn.setAttribute("aria-pressed", "true");
                }
                updateSelectionCount();
            });
        });

        const verifyBtn = document.getElementById("verify-image-btn");
        if (verifyBtn) {
            verifyBtn.addEventListener("click", () => {
                submitJson("/check/image", { selectedSlots: Array.from(selectedSlots) }, verifyBtn);
            });
        }
    } else if (checkType === "cursor_motion") {
        const MAX_SAMPLES = 500;
        const samples = [];
        const motionZone = document.getElementById("motion-zone");

        function recordPointerEvent(event) {
            if (samples.length === 0 && motionZone) {
                motionZone.classList.add("is-active");
            }
            if (samples.length >= MAX_SAMPLES) {
                return;
            }
            samples.push({
                x: Math.round(event.clientX * 100) / 100,
                y: Math.round(event.clientY * 100) / 100,
                t: Math.round(event.timeStamp),
                type: event.type
            });
        }

        // Pointer Events unify mouse and touch interactions with one listener set
        document.addEventListener("pointermove", recordPointerEvent, { passive: true });
        document.addEventListener("pointerdown", recordPointerEvent, { passive: true });
        document.addEventListener("pointerup", recordPointerEvent, { passive: true });

        const continueBtn = document.getElementById("continue-cursor-btn");
        if (continueBtn) {
            continueBtn.addEventListener("click", () => {
                submitJson("/check/cursor", { samples: samples }, continueBtn);
            });
        }
    }
})();
