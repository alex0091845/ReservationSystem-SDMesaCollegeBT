import { monthNames, weekdayNames } from "../utils/dateUtils.js";
import { renderDayView } from "./dayView.js";
import { renderMonthStage } from "./monthStage.js";
import { renderYearView } from "./yearView.js";

// Zoom levels the big calendar panel can show, from farthest out to closest in.
const ZOOM_LEVELS = [
    { id: "year", label: "Year" },
    { id: "month", label: "Month" },
    { id: "week", label: "Week" },
    { id: "day", label: "Day" }
];

// The latest "go up one level" action, kept so the Esc key can use it.
// It is null at the top level (Year). The zoom level itself still lives in main.js.
let zoomOut = null;
let isEscapeBound = false;

// Remembered only so a change of level can be animated: which level was showing last,
// and where in the panel the last click landed (the zoom grows out from that spot).
let lastZoomLevel = null;
let lastPointer = null;
let isPointerBound = false;

// Phones skip the Week level (the week strip in the Day view covers it), so on a
// phone Back from Day goes straight to Month, and a day tapped in the Month view
// opens that day. Same breakpoint as the phone layout.
const phoneQuery = window.matchMedia("(max-width: 720px)");

// The last nav draw, kept so the panel can be redrawn when the screen crosses the
// phone breakpoint (the Back pill's label and what a tapped day opens depend on it).
let lastNavDraw = null;
let isPhoneQueryBound = false;

// Draws the phone Back pill and desktop zoom buttons, then shows the panel
// for the current zoom level. State lives in main.js; this module only renders.
export function renderZoomStage({
    weekView,
    zoomLevel,
    year,
    selectedDate,
    reservedEvents,
    onSetZoomLevel,
    onShowYear,
    onSelectMonth,
    onChangeMonth,
    onSelectWeek,
    onOpenDay,
    onSelectDate,
    openEventModal
}) {
    if (!weekView) {
        return;
    }

    const bar = getOrCreateChild(weekView, "zoom-bar", "prepend");
    const nav = getOrCreateChild(bar, "zoom-nav", "append");
    const actions = getOrCreateChild(bar, "zoom-actions", "append");
    const toolbar = weekView.querySelector(".zoom-toolbar") ||
        getOrCreateChild(bar, "zoom-toolbar", "append");
    //const toolbar = getOrCreateChild(actions, "zoom-toolbar", "append");
    const yearStage = getOrCreateChild(weekView, "year-stage", "append");
    const monthStage = getOrCreateChild(weekView, "month-stage", "append");
    const dayStage = getOrCreateChild(weekView, "day-stage", "append");
    const todaySlot = getOrCreateChild(weekView, "zoom-today", "append");
    let activeHeader = null;

    // Redrawing below replaces the header's arrow buttons. If one had keyboard focus,
    // remember which one (0 = previous, 1 = next) so focus can move to its replacement.
    const focusedArrow = weekView.contains(document.activeElement)
        ? document.activeElement.closest(".circle-NavBtn")
        : null;
    const focusedArrowIndex = focusedArrow
        ? [...focusedArrow.parentElement.querySelectorAll(".circle-NavBtn")].indexOf(focusedArrow)
        : -1;

    // CSS in zoom-calendar.css hides the week header and grid while another level is showing.
    weekView.dataset.zoomLevel = zoomLevel;
    const navLostFocus = renderNav(nav, { zoomLevel, year, selectedDate, onSetZoomLevel });
    renderTodayButton(todaySlot, { zoomLevel, year, selectedDate, onSelectDate });
    renderToolbar(toolbar, zoomLevel, onSetZoomLevel);
    bindEscapeOnce();
    bindPhoneQueryOnce();

    yearStage.hidden = zoomLevel !== "year";
    monthStage.hidden = zoomLevel !== "month";
    dayStage.hidden = zoomLevel !== "day";
    yearStage.innerHTML = "";
    monthStage.innerHTML = "";
    dayStage.innerHTML = "";

    if (zoomLevel === "year") {
        renderYearView({
            container: yearStage,
            year,
            selectedDate,
            reservedEvents,
            onShowYear,
            onSelectMonth
        });
        activeHeader = yearStage.querySelector(".year-header");

        // The Back pill hides at Year. If it had keyboard focus, hand focus to the month
        // we came from, so focus doesn't drop to the top of the page. (The pill only
        // shows on phones, where the zoom buttons are hidden, so they can't take it.)
        if (navLostFocus) {
            yearStage.querySelectorAll(".year-month")[selectedDate.getMonth()]?.focus();
        }
    }

    if (zoomLevel === "month") {
        renderMonthStage({
            container: monthStage,
            selectedDate,
            reservedEvents,
            onChangeMonth,
            onSelectWeek,
            // Phones have no Week level, so there a tapped day opens in the Day view.
            onOpenDay: phoneQuery.matches ? onOpenDay : null,
            openEventModal
        });
        activeHeader = monthStage.querySelector(".month-header");
    }

    if (zoomLevel === "week") {
        activeHeader = weekView.querySelector(":scope > .week-view-header");
    }

    if (zoomLevel === "day") {
        renderDayView({
            container: dayStage,
            selectedDate,
            reservedEvents,
            onSelectDate,
            openEventModal
        });
        activeHeader = dayStage.querySelector(".day-header");
    }

    if (activeHeader) {
        activeHeader.appendChild(toolbar);
    }

    // Give keyboard focus back to the same arrow in the new header (see above).
    if (focusedArrowIndex !== -1) {
        activeHeader?.querySelectorAll(".circle-NavBtn")[focusedArrowIndex]?.focus();
    }
    //bar.hidden = true;

    bindPointerOnce(weekView);
    playZoomAnimation(weekView, zoomLevel);
}

function getOrCreateChild(parent, className, position) {
    const existing = parent.querySelector(`:scope > .${className}`);

    if (existing) {
        return existing;
    }

    const child = document.createElement("div");

    child.classList.add(className);
    parent[position](child);

    return child;
}

// The words for one level, e.g. "2026", "October", "Week of Oct 4", "Fri, Oct 9".
// The Back pill shows the one for the level above.
function getLevelLabel(levelId, { zoomLevel, year, selectedDate }) {
    if (levelId === "year") {
        // In the Year view the arrows can move to a year other than the selected date's.
        return String(zoomLevel === "year" ? year : selectedDate.getFullYear());
    }

    if (levelId === "month") {
        return monthNames[selectedDate.getMonth()];
    }

    if (levelId === "week") {
        const weekStart = new Date(selectedDate);

        weekStart.setDate(selectedDate.getDate() - selectedDate.getDay());

        return `Week of ${formatShortDate(weekStart)}`;
    }

    return `${weekdayNames[selectedDate.getDay()]}, ${formatShortDate(selectedDate)}`;
}

function formatShortDate(dateObj) {
    return `${monthNames[dateObj.getMonth()].slice(0, 3)} ${dateObj.getDate()}`;
}

// The Back pill names the level above, e.g. "‹ November", and zooms out to it.
// It shows on phones only; CSS hides it on wider screens, where the Year / Month /
// Week / Day buttons do the same job and Esc still zooms out.
// Returns true when the pill had keyboard focus and is now hidden (at Year).
function renderNav(nav, { zoomLevel, year, selectedDate, onSetZoomLevel }) {
    const parentLevel = getParentLevel(zoomLevel);
    const labelContext = { zoomLevel, year, selectedDate };
    const hadFocus = nav.contains(document.activeElement);

    lastNavDraw = { nav, args: { zoomLevel, year, selectedDate, onSetZoomLevel } };
    zoomOut = parentLevel ? () => onSetZoomLevel(parentLevel.id) : null;
    nav.innerHTML = "";

    const backButton = document.createElement("button");

    backButton.type = "button";
    backButton.classList.add("zoom-back-btn");
    backButton.hidden = !parentLevel;

    if (parentLevel) {
        const parentLabel = getLevelLabel(parentLevel.id, labelContext);

        backButton.title = "Back (Esc)";
        backButton.setAttribute("aria-label", `Back to ${parentLabel}`);
        backButton.append(createBackChevron(), parentLabel);
        backButton.addEventListener("click", zoomOut);
    }

    nav.append(backButton);

    // Redrawing replaces the button, so hand keyboard focus back to the new Back pill.
    if (hadFocus && parentLevel) {
        backButton.focus();
    }

    return hadFocus && !parentLevel;
}

// The level Back goes up to, or null at Year. On a phone, Day goes up to Month.
function getParentLevel(zoomLevel) {
    if (zoomLevel === "day" && phoneQuery.matches) {
        return ZOOM_LEVELS.find(level => level.id === "month");
    }

    const currentIndex = ZOOM_LEVELS.findIndex(level => level.id === zoomLevel);

    return ZOOM_LEVELS[currentIndex - 1] || null;
}

// A "‹" chevron drawn as an icon, so it lines up with the text. Screen readers skip it;
// they hear the pill's full name ("Back to November") instead.
function createBackChevron() {
    const svgNS = "http://www.w3.org/2000/svg";
    const icon = document.createElementNS(svgNS, "svg");
    const path = document.createElementNS(svgNS, "path");

    icon.classList.add("zoom-back-icon");
    icon.setAttribute("width", "20");
    icon.setAttribute("height", "20");
    icon.setAttribute("viewBox", "0 0 24 24");
    icon.setAttribute("aria-hidden", "true");
    icon.setAttribute("focusable", "false");
    path.setAttribute("d", "M15 5l-7 7 7 7");
    icon.appendChild(path);

    return icon;
}

// Redraws the panel at the same zoom level when the screen crosses the phone breakpoint,
// as a reload would. CSS swaps the Back pill and the zoom buttons on its own, but the
// pill's label and target (Day goes up to Week on a laptop, to Month on a phone) and
// what a day tapped in the Month view opens are set when the panel is drawn.
function bindPhoneQueryOnce() {
    if (isPhoneQueryBound) {
        return;
    }

    isPhoneQueryBound = true;

    phoneQuery.addEventListener("change", () => {
        if (lastNavDraw && lastNavDraw.nav.isConnected) {
            lastNavDraw.args.onSetZoomLevel(lastNavDraw.args.zoomLevel);
        }
    });
}

// Esc zooms out one level. Bound once; it always uses the latest zoomOut action.
function bindEscapeOnce() {
    if (isEscapeBound) {
        return;
    }

    isEscapeBound = true;

    // "true" makes this run before main.js's own Esc handler, so an open event
    // window is still open when we check for it and Esc closes only that window.
    document.addEventListener(
        "keydown",
        event => {
            if (event.key !== "Escape" || !zoomOut) {
                return;
            }

            if (document.querySelector(".modal-overlay.active")) {
                return;
            }

            if (event.target instanceof Element && event.target.closest("input, textarea, select")) {
                return;
            }

            zoomOut();
        },
        true
    );
}

function renderToolbar(toolbar, zoomLevel, onSetZoomLevel) {
    toolbar.innerHTML = "";
    toolbar.setAttribute("role", "group");
    toolbar.setAttribute("aria-label", "Calendar zoom level");

    ZOOM_LEVELS.forEach(level => {
        const button = document.createElement("button");

        button.type = "button";
        button.classList.add("zoom-level-btn");
        button.textContent = level.label;
        button.setAttribute("aria-pressed", String(level.id === zoomLevel));
        button.addEventListener("click", () => onSetZoomLevel(level.id));
        toolbar.appendChild(button);
    });
}

// Remembers where the last click inside the panel landed. Clicks on the bar at the top
// (Back pill, zoom buttons) are ignored, so those zoom from the middle instead.
function bindPointerOnce(weekView) {
    if (isPointerBound) {
        return;
    }

    isPointerBound = true;

    weekView.addEventListener("pointerdown", event => {
        const isOnBar = event.target instanceof Element && event.target.closest(".zoom-bar");

        lastPointer = isOnBar ? null : { x: event.clientX, y: event.clientY };
    });
}

// Plays a short scale-and-fade when the zoom level has changed since the last draw.
// Zooming in grows out from the spot that was clicked; zooming out settles back from slightly larger.
function playZoomAnimation(weekView, zoomLevel) {
    const previousLevel = lastZoomLevel;
    const pointer = lastPointer;

    lastZoomLevel = zoomLevel;
    lastPointer = null;

    if (previousLevel === null || previousLevel === zoomLevel) {
        return;
    }

    // People who ask their device for less motion get an instant switch.
    if (window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
        return;
    }

    const levelIds = ZOOM_LEVELS.map(level => level.id);
    const isZoomingIn = levelIds.indexOf(zoomLevel) > levelIds.indexOf(previousLevel);
    const animationClass = isZoomingIn ? "zoom-anim-in" : "zoom-anim-out";

    // Everything in the panel except the bar at the top takes part.
    Array.from(weekView.children).forEach(child => {
        if (child.classList.contains("zoom-bar") || child.offsetParent === null) {
            return;
        }

        const box = child.getBoundingClientRect();

        child.style.transformOrigin = isZoomingIn && pointer
            ? `${pointer.x - box.left}px ${pointer.y - box.top}px`
            : "50% 0";

        // Removing the class and reading a size first lets the animation restart on a quick second zoom.
        child.classList.remove("zoom-anim-in", "zoom-anim-out");
        void child.offsetWidth;
        child.classList.add(animationClass);
        child.addEventListener("animationend", () => {
            child.classList.remove(animationClass);
            child.style.transformOrigin = "";
        }, { once: true });
    });
}

// A "Today" button that jumps back to today without changing the zoom level.
// It is switched off while today is already on screen.
function renderTodayButton(slot, { zoomLevel, year, selectedDate, onSelectDate }) {
    const now = new Date();
    const hadFocus = slot.contains(document.activeElement);
    const isShowingToday = zoomLevel === "year"
        ? year === now.getFullYear()
        : selectedDate.getFullYear() === now.getFullYear() &&
            selectedDate.getMonth() === now.getMonth() &&
            selectedDate.getDate() === now.getDate();
    const button = document.createElement("button");

    button.type = "button";
    button.classList.add("zoom-today-btn");
    button.textContent = "Go To Today";
    button.disabled = isShowingToday;
    button.addEventListener("click", () => {
        onSelectDate(new Date(now.getFullYear(), now.getMonth(), now.getDate()));
    });

    slot.innerHTML = "";
    slot.appendChild(button);

    // Redrawing replaces the button, so hand keyboard focus back to the new one.
    if (hadFocus && !isShowingToday) {
        button.focus();
    }
}
