import "@fontsource-variable/manrope";
import "@fontsource-variable/space-grotesk";
import "./styles.css";
import { animate } from "motion/mini";

const systemTheme = window.matchMedia("(prefers-color-scheme: dark)");
const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
const themeToggle = document.querySelector(".theme-toggle");
const themeColor = document.querySelector('meta[name="theme-color"]');
let manualTheme;

try {
  manualTheme = localStorage.getItem("omnimesh-theme");
} catch {
  manualTheme = null;
}

function applyTheme() {
  const dark = manualTheme === "dark" || (manualTheme !== "light" && systemTheme.matches);
  document.documentElement.dataset.theme = dark ? "dark" : "light";
  themeToggle.setAttribute("aria-pressed", String(dark));
  themeColor.setAttribute("content", dark ? "#0D0D0D" : "#F2F7FB");
}

themeToggle.addEventListener("click", () => {
  manualTheme = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
  try {
    localStorage.setItem("omnimesh-theme", manualTheme);
  } catch {
    // The selected theme still works for the current page.
  }
  applyTheme();
});
systemTheme.addEventListener("change", applyTheme);
applyTheme();

const preview = document.querySelector("[data-delivery-preview]");
const replay = preview.querySelector(".preview-replay");
const track = preview.querySelector(".transfer__track");
const packet = preview.querySelector(".transfer__packet");
const senderState = preview.querySelector("#sender-state");
const deliveryState = preview.querySelector("#delivery-state");
const receivedMessage = preview.querySelector(".endpoint__bubble--received");

async function playDelivery() {
  if (preview.hasAttribute("data-playing") || reducedMotion.matches) return;
  preview.setAttribute("data-playing", "");
  replay.setAttribute("aria-disabled", "true");
  senderState.textContent = "Sending";
  deliveryState.textContent = "Waiting";
  try {
    const distance = Math.max(0, track.clientWidth - packet.offsetWidth);
    await animate(
      packet,
      { transform: ["translateX(0)", "translateX(" + distance + "px)"], opacity: [0, 1, 1, 0] },
      { duration: 1.25, ease: [0.3, 0, 0.25, 1] },
    ).finished;
    animate(receivedMessage, { opacity: [0.2, 1] }, { duration: 0.26 });
  } finally {
    senderState.textContent = "Message sent";
    deliveryState.textContent = "Delivered";
    preview.removeAttribute("data-playing");
    replay.removeAttribute("aria-disabled");
  }
}

replay.addEventListener("click", playDelivery);
if (!reducedMotion.matches) {
  const visible = new IntersectionObserver((entries) => {
    if (entries.some((entry) => entry.isIntersecting)) {
      visible.disconnect();
      playDelivery();
    }
  }, { threshold: 0.6 });
  visible.observe(preview);
}

const routes = {
  bluetooth: {
    icon: "bluetooth",
    title: "Bluetooth mesh",
    detail: "Nearby phones exchange messages over Bluetooth. Another Sasayaki phone can relay the encrypted message when you’re out of direct range.",
  },
  wifi: {
    icon: "wifi",
    title: "Shared local Wi-Fi",
    detail: "Connect both phones to the same Wi-Fi network or hotspot. They can exchange messages even if that network has no internet.",
  },
  internet: {
    icon: "globe",
    title: "Internet Mode",
    detail: "Both phones can reach a shared Nostr relay over Wi-Fi or mobile data. Internet Mode is off by default and can be enabled in Settings.",
  },
  qr: {
    icon: "qr",
    title: "Animated QR",
    detail: "With Bluetooth, Wi-Fi, and internet off, the sender can show an animated QR code. The recipient scans it in Sasayaki to bring the queued message into chat.",
  },
};

const routePanel = document.querySelector("[data-routes]");
const buttons = [...routePanel.querySelectorAll("[data-route]")];
const glyph = document.querySelector("#route-glyph");
const title = document.querySelector("#route-title");
const detail = document.querySelector("#route-detail");
const signal = routePanel.querySelector(".route-connection__signal");
const signalTrack = routePanel.querySelector(".route-connection__line");
let playingSignal;

for (const button of buttons) {
  button.addEventListener("click", () => {
    if (button.getAttribute("aria-pressed") === "true") return;
    const route = routes[button.dataset.route];

    for (const candidate of buttons) {
      candidate.setAttribute("aria-pressed", String(candidate === button));
    }

    glyph.setAttribute("href", "#" + route.icon);
    title.textContent = route.title;
    detail.textContent = route.detail;

    if (!reducedMotion.matches) {
      playingSignal?.stop();
      playingSignal = animate(
        signal,
        { transform: ["translateX(0)", "translateX(" + signalTrack.clientWidth + "px)"], opacity: [0, 1, 1, 0] },
        { duration: 0.58, ease: "easeOut" },
      );
    }
  });
}
