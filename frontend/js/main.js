import { cancelEvent, createEvents, getAttendees, getCurrentSession, getEventTypes, getEvents, logoutUser, updateEvent } from "./api.js";import { sortReservedEvents } from "./utils/dateUtils.js";
import { getSampleEvents } from "./dev/sampleEvents.js"; // DEV ONLY
import { renderWeekView, updateCurrentTimeIndicator } from "./ui/weekView.js";
import { renderZoomStage } from "./ui/zoomController.js";
import { renderUpcomingEvents } from "./ui/upcomingEvents.js";
import { renderMyEvents } from "./ui/myEvents.js";
import { renderCheckInEvents } from "./ui/checkInEvents.js";
import { renderEventAttendees } from "./ui/attendees.js";
import { createModalController, currentEventLink } from "./ui/modal.js";
import { renderEventTypeOptions } from "./ui/eventTypeOptions.js";
import { createReservationTimePicker } from "./ui/reservationTimePicker.js";
import { createActionMenu } from "./ui/actionMenu.js";
import {
    applyReservationFormDraft,
    clearReservationFormDraftFields,
    collectReservationFormDraft,
    createReservationDraftAutosave,
    discardDraftAfterReservationAction,
    showDraftExitPrompt
} from "./ui/reservationDrafts.js";
import {
    validateEditedReservations,
    getReservationSeries,
    deleteReservationSeries,
    bindBackdropClose,
    removeReservations,
    splitCancelledReservations,
    moveReservationToCancelled,
    setReservationModalReadOnly,
    getDeleteMenuLabel,
    getCancelConfirmMessage,
    willCancelDelete,
    setCancelButtonLabels,
    openCancelResultModal,
    bindCancelResultModal
} from "./utils/reservationEditing.js";


// Makes all page elements accessible in one place
const elements = {
    leftColumn: document.querySelector(".left-column"),
    weekViewTitle: document.getElementById("weekViewTitle"),
    prevWeekBtn: document.getElementById("prevWeekBtn"),
    nextWeekBtn: document.getElementById("nextWeekBtn"),
    sidePanel: document.getElementById("sidePanel"),
    weekViewWrapper: document.getElementById("weekViewWrapper"),
    upcomingEventsList: document.getElementById("upcomingEventsList"),
    myEventsWidget: document.getElementById("myEventsWidget"),
    myEventsList: document.getElementById("myEventsList"),
    myEventsToggle: document.getElementById("myEventsToggle"),
    cancelResultModalOverlay: document.getElementById("cancelResultModalOverlay"),
    checkInWidget: document.getElementById("checkInWidget"),
    checkInWidgetDate: document.getElementById("checkInWidgetDate"),
    checkInWidgetList: document.getElementById("checkInWidgetList"),
    facultyReservationModalOverlay: document.getElementById("facultyReservationModalOverlay"),
    facultyReservationModalCloseBtn: document.getElementById("facultyReservationModalCloseBtn"),
    qrCodeBtn: document.getElementById("qrCodeBtn"),    
    qrModalOverlay: document.getElementById("qrModalOverlay"),
    qrModalCloseBtn: document.getElementById("qrModalCloseBtn"),
    shareLinkBtn: document.getElementById("shareLinkBtn"),
    shareLinkModalOverlay: document.getElementById("shareLinkModalOverlay"),
    shareLinkModalCloseBtn: document.getElementById("shareLinkModalCloseBtn"),
    shareLinkValue: document.getElementById("shareLinkValue"),
    copyShareLinkBtn: document.getElementById("copyShareLinkBtn"),
    facultyReservationCancelBtn: document.getElementById("facultyReservationCancelBtn"),
    facultyReservationCancelReservationBtn: document.getElementById("facultyReservationCancelReservationBtn"),
    facultyReservationDeleteBtn: document.getElementById("facultyReservationDeleteBtn"),
    facultyReservationDeleteSeriesBtn: document.getElementById("facultyReservationDeleteSeriesBtn"),
    facultyReservationDeleteMenuBtn: document.getElementById("facultyReservationDeleteMenuBtn"),
    facultyReservationDeleteOptions: document.getElementById("facultyReservationDeleteOptions"),
    facultyReservationSaveDraftBtn: document.getElementById("facultyReservationSaveDraftBtn"),
    facultyReservationClearBtn: document.getElementById("facultyReservationClearBtn"),
    facultyReservationDraftBadge: document.getElementById("facultyReservationDraftBadge"),
    facultyReservationForm: document.getElementById("facultyReservationForm"),
    facultyReservationSubmitBtn: document.getElementById("facultyReservationSubmitBtn"),
    facultyReservationStatus: document.getElementById("facultyReservationStatus"),
    facultyReservationAttendeesList: document.getElementById("facultyReservationAttendeesList"),
    facultyReservationAttendeesCount: document.getElementById("facultyReservationAttendeesCount"),
    facultyReservationType: document.getElementById("facultyReservationType"),
    eventModalOverlay: document.getElementById("eventModalOverlay"),
    modalCloseBtn: document.getElementById("modalCloseBtn"),
    modalEventTitle: document.getElementById("modalEventTitle"),
    modalEventDepartment: document.getElementById("modalEventDepartment"),
    modalDate: document.getElementById("modalDate"),
    modalTime: document.getElementById("modalTime"),
    modalDescription: document.getElementById("modalDescription"),
    modalEventType: document.getElementById("modalEventType"),
    modalIsPublic: document.getElementById("modalIsPublic"),
    modalHost: document.getElementById("modalHost"),
    eventCheckInSection: document.getElementById("eventCheckInSection"),
    eventCheckInForm: document.getElementById("eventCheckInForm"),
    eventCheckInSubmitBtn: document.getElementById("eventCheckInSubmitBtn"),
    eventCheckInStatus: document.getElementById("eventCheckInStatus"),
    unavailableModalOverlay: document.getElementById("unavailableModalOverlay"),
    unavailableModalCloseBtn: document.getElementById("unavailableModalCloseBtn"),
    unavailableModalTitle: document.getElementById("unavailableModalTitle"),
    unavailableModalDate: document.getElementById("unavailableModalDate"),
    unavailableModalReason: document.getElementById("unavailableModalReason"),
    openReservationModalBtn: document.getElementById("openReservationModalBtn"),
    adminDashboardBtn: document.getElementById("adminDashboardBtn"),
    loginBtn: document.getElementById("loginBtn"),
    navTitle: document.querySelector(".nav-title"),
    navUserIdentity: document.getElementById("navUserIdentity"),
    navUserInitials: document.getElementById("navUserInitials"),
    navUserName: document.getElementById("navUserName"),
    calendarQRCodeBtn: document.getElementById("calendarQRCodeBtn"),
    calendarQRCodeModalOverlay: document.getElementById("calendarQRModalOverlay"),
    calendarQRCodeModal: document.getElementById("calendarQRModal"),
    calendarQRCodeModalCloseBtn: document.getElementById("calendarQRModalCloseBtn"),
    mapLinkBtnDesktop: document.getElementById("mapLinkBtnDesktop"),
    mapLinkBtnMobile: document.getElementById("mapLinkBtnMobile")
};

const facultyReservationDeleteMenu = createActionMenu({
    trigger: elements.facultyReservationDeleteMenuBtn,
    menu: elements.facultyReservationDeleteOptions
});

let isFacultyLoggedIn =
    sessionStorage.getItem("facultyLoggedIn") === "true";
let currentUserId = sessionStorage.getItem("currentUserId");
let currentUserRole = sessionStorage.getItem("currentUserRole") || "";
if (elements.openReservationModalBtn) {
    elements.openReservationModalBtn.disabled = !isFacultyLoggedIn;
    elements.openReservationModalBtn.title = !isFacultyLoggedIn
        ? "Faculty login required"
        : "";
}

// New event loading system
let reservedEvents = [];
// Only reaches faculty and admins; shown in My Events, never on the calendar
let cancelledEvents = [];
// Which My Events list is showing: "upcoming" or "past"
let myEventsView = "upcoming";
let attendees = [];
let eventTypes = [];
let currentUser = null;
let selectedFacultyReservation = null;
let facultyReservationClosePromptOpen = false;
let appInitialized = false;
const facultyReservationTimePicker = createReservationTimePicker({
    container: document.getElementById("facultyReservationTimePicker"),
    summaryElement: document.getElementById("facultyReservationTimeSummary"),
    startInput: document.getElementById("facultyReservationStart"),
    endInput: document.getElementById("facultyReservationEnd")
});
const facultyReservationDraftAutosave = createReservationDraftAutosave({
    form: elements.facultyReservationForm,
    timePicker: facultyReservationTimePicker,
    draftType: "edit",
    getSourceEventId: () => selectedFacultyReservation?.id,
    getHostUserId: () => {
        return document.getElementById("facultyReservationHostUserId")?.value ||
            currentUser?.id ||
            currentUserId;
    },
    collectPayload: () => collectReservationFormDraft(
        elements.facultyReservationForm,
        facultyReservationTimePicker
    ),
    applyPayload: payload => {
        applyReservationFormDraft(
            elements.facultyReservationForm,
            facultyReservationTimePicker,
            payload
        );
    },
    badgeElement: elements.facultyReservationDraftBadge,
    saveButton: elements.facultyReservationSaveDraftBtn,
    onSaveSuccess: () => {
        setFacultyReservationStatus("Draft saved.", "success");
    },
    onSaveError: () => {
        setFacultyReservationStatus("Could not save this draft. Please try again.", "error");
    }
});

async function loadEvents() {
    const eventTypesPromise = loadEventTypes();
    const reservedEventsPromise = loadReservedEvents();
    const sessionUser = await syncSessionFromBackend();

    renderAll();

    await Promise.allSettled([
        loadCurrentUser(sessionUser),
        eventTypesPromise,
        reservedEventsPromise,
        loadAttendees()
    ]);

    renderAll();
}

async function loadEventTypes() {
    try {
        eventTypes = await getEventTypes();
    } catch (error) {
        console.error("Error loading event types:", error);
        eventTypes = [];
    }

    renderEventTypeOptions(elements.facultyReservationType, eventTypes);
}

async function loadReservedEvents() {
    try {
        const { active, cancelled } = splitCancelledReservations(await getEvents());

        reservedEvents = active;
        cancelledEvents = cancelled;

        sortReservedEvents(reservedEvents);
        sortReservedEvents(cancelledEvents);
    } catch (error) {
        console.error("Error loading events:", error);

        // DEV ONLY: with no backend running locally, show fake events instead of an empty calendar.
        const isLocalDev = ["localhost", "127.0.0.1"].includes(window.location.hostname);

        reservedEvents = isLocalDev ? getSampleEvents() : [];
        sortReservedEvents(reservedEvents);
    }

    openLinkedEvent();
    renderAll();
}

async function loadCurrentUser(sessionUser = null) {
    if (!isFacultyLoggedIn || isCurrentSessionAdmin() || !currentUserId) {
        return;
    }

    if (sessionUser && String(sessionUser.id) === String(currentUserId)) {
        currentUser = sessionUser;
        return;
    }

    if (currentUser && String(currentUser.id) === String(currentUserId)) {
        return;
    }

    try {
        const sessionUser = await getCurrentSession();

        currentUser =
            sessionUser && String(sessionUser.id) === String(currentUserId)
                ? sessionUser
                : getStoredCurrentUser();
    } catch (error) {
        console.error("Error loading current user:", error);
        currentUser = getStoredCurrentUser();
    }
}

function getStoredCurrentUser() {
    if (!currentUserId) {
        return null;
    }

    return {
        id: currentUserId,
        email: sessionStorage.getItem("currentUserEmail") || "",
        role_name: currentUserRole
    };
}

// Initializes selected date to today's date
const today = new Date();

const state = {
    selectedDate: new Date(
        today.getFullYear(),
        today.getMonth(),
        today.getDate()
    ),

    currentYear: today.getFullYear(),
    currentMonth: today.getMonth(),
    // On a phone the week grid only fits about half the week, so the page starts on a single day.
    // The page now starts on a single day view by default on any device
    zoomLevel: "day"
};

// Pulls open and close functions from modal file
const {
    openEventModal,
    closeEventModal,
    openUnavailableModal,
    closeUnavailableModal
} = createModalController(elements);

// Syncs calendar widget date with week-view widget date
function syncCalendarToSelectedDate() {
    state.currentYear =
        state.selectedDate.getFullYear();

    state.currentMonth =
        state.selectedDate.getMonth();
}

// Changes selected date and updates calendar widget
function setSelectedDate(date) {
    state.selectedDate = date;

    syncCalendarToSelectedDate();

    renderAll();
}

// Changes selected date by given offset: useful for moving forward or back 1 week
function moveSelectedDateByDays(dayOffset) {
    const updated = new Date(state.selectedDate);

    updated.setDate(
        updated.getDate() + dayOffset
    );

    setSelectedDate(updated);
}

// Changes selected month by given offset
function changeMonth(monthOffset) {
    state.currentMonth += monthOffset;

    // If moving back one month from January, subtracts from the current year
    if (state.currentMonth < 0) {
        state.currentMonth = 11;
        state.currentYear--;
    }

    // If moving forward one month from December, adds to the current year
    if (state.currentMonth > 11) {
        state.currentMonth = 0;
        state.currentYear++;
    }

    // Finds number of days in new month and restricts output to last valid day
    const daysInMonth = new Date(
        state.currentYear,
        state.currentMonth + 1,
        0
    ).getDate();

    const safeDay = Math.min(
        state.selectedDate.getDate(),
        daysInMonth
    );

    state.selectedDate = new Date(
        state.currentYear,
        state.currentMonth,
        safeDay
    );

    renderAll();
}

// Zoom calendar (prototype): switches the big panel between zoom levels.
function setZoomLevel(zoomLevel) {
    state.zoomLevel = zoomLevel;

    renderAll();
}

// Shows another year in the Year view (the small month calendar follows along).
function showYear(year) {
    state.currentYear = year;

    renderAll();
}

// Clicking a month in the Year view zooms in to that month.
function zoomIntoMonth(year, month) {
    const isThisMonth = today.getFullYear() === year && today.getMonth() === month;

    state.zoomLevel = "month";

    setSelectedDate(new Date(year, month, isThisMonth ? today.getDate() : 1));
}

// Clicking a week row in the Month view zooms in to that week.
function zoomIntoWeek(date) {
    state.zoomLevel = "week";

    setSelectedDate(date);
}

// Clicking a day header in the Week view (or, on a phone, a day in the Month view)
// zooms in to that day.
function zoomIntoDay(date) {
    state.zoomLevel = "day";

    setSelectedDate(date);
}

// Draws all the page elements
function renderAll() {
    renderApplicationTitle();
    updateCreateReservationButtonState();
    updateAdminDashboardButtonState();
    renderCurrentUserIdentity();
    renderSideWidget();

    renderWeekView({
        weekViewWrapper: elements.weekViewWrapper,
        weekViewTitle: elements.weekViewTitle,
        selectedDate: state.selectedDate,
        reservedEvents,
        onSelectDate: setSelectedDate,
        onOpenDay: zoomIntoDay,
        openEventModal: openCalendarEvent
    });

    renderZoomStage({
        weekView: elements.weekViewWrapper?.closest(".week-view"),
        zoomLevel: state.zoomLevel,
        year: state.currentYear,
        selectedDate: state.selectedDate,
        reservedEvents,
        onSetZoomLevel: setZoomLevel,
        onShowYear: showYear,
        onSelectMonth: zoomIntoMonth,
        onChangeMonth: changeMonth,
        onSelectWeek: zoomIntoWeek,
        onOpenDay: zoomIntoDay,
        onSelectDate: setSelectedDate,
        openEventModal: openCalendarEvent
    });

    renderUpcomingEvents(
        elements.upcomingEventsList,
        today,
        reservedEvents,
        openCalendarEvent
    );

    syncSideWidgetMaxHeight();
}

function renderApplicationTitle() {
    const titleText = isFacultyLoggedIn
        ? "BT-216 Reservations"
        : "BT-216 Events";

    if (elements.navTitle) {
        elements.navTitle.textContent = titleText;
    }

    document.title = titleText;
}

async function handleReservationCreated(event) {
    const createdReservations = normalizeCreatedReservations(event.detail);

    if (createdReservations.length === 0) {
        return;
    }

    const createdReservationIds = new Set(
        createdReservations
            .map(reservation => reservation.id)
            .filter(id => id !== undefined && id !== null)
            .map(id => String(id))
    );

    reservedEvents = [
        ...reservedEvents.filter(reservation => {
            return !createdReservationIds.has(String(reservation.id));
        }),
        ...createdReservations
    ];

    sortReservedEvents(reservedEvents);
    selectReservationDate(createdReservations[0]);

    await loadAttendees();
    renderAll();
}

function normalizeCreatedReservations(detail) {
    const reservations = Array.isArray(detail?.reservations)
        ? detail.reservations
        : [detail?.reservation];

    return reservations
        .map(getRenderableReservation)
        .filter(Boolean);
}

function getRenderableReservation(reservation) {
    if (!reservation || typeof reservation !== "object") {
        return null;
    }

    const hostUserId =
        reservation.host_user_id ??
        reservation.user_id ??
        reservation.host_user?.id ??
        currentUser?.id;

    const hostUser =
        reservation.host_user ||
        reservation.users ||
        (
            currentUser && String(currentUser.id) === String(hostUserId)
                ? currentUser
                : null
        );

    return {
        ...reservation,
        host_user_id: hostUserId,
        start_time: reservation.start_time ?? reservation.start,
        end_time: reservation.end_time ?? reservation.end,
        host_user: hostUser || reservation.host_user
    };
}

function selectReservationDate(reservation) {
    const reservationDate = new Date(reservation.start_time);

    if (Number.isNaN(reservationDate.getTime())) {
        return;
    }

    state.selectedDate = new Date(
        reservationDate.getFullYear(),
        reservationDate.getMonth(),
        reservationDate.getDate()
    );

    syncCalendarToSelectedDate();
}

async function loadAttendees() {
    if (!isFacultyLoggedIn) {
        attendees = [];
        return;
    }

    try {
        attendees = await getAttendees();
    } catch (error) {
        console.error("Error loading attendees:", error);
        attendees = [];
    }
}

async function syncSessionFromBackend() {
    try {
        const sessionUser = await getCurrentSession();

        if (!sessionUser?.id) {
            return null;
        }

        storeSessionUser(sessionUser);

        currentUser = sessionUser;

        return sessionUser;
    } catch (error) {
        if (error.status === 401) {
            clearStoredSession();
        }

        return null;
    }
}

function storeSessionUser(user) {
    isFacultyLoggedIn = true;
    currentUserId = String(user.id);
    currentUserRole = getUserRoleName(user);

    sessionStorage.setItem("facultyLoggedIn", "true");
    sessionStorage.setItem("currentUserId", currentUserId);
    sessionStorage.setItem("currentUserEmail", user.email || "");
    sessionStorage.setItem("currentUserRole", currentUserRole);

    if (currentUserRole.toLowerCase() === "admin") {
        sessionStorage.setItem("adminLoggedIn", "true");
    } else {
        sessionStorage.removeItem("adminLoggedIn");
    }
}

function clearStoredSession() {
    isFacultyLoggedIn = false;
    currentUserId = null;
    currentUserRole = "";
    currentUser = null;

    sessionStorage.removeItem("adminLoggedIn");
    sessionStorage.removeItem("facultyLoggedIn");
    sessionStorage.removeItem("currentUserId");
    sessionStorage.removeItem("currentUserEmail");
    sessionStorage.removeItem("currentUserRole");
}

function renderSideWidget() {
    syncSideWidgetPlacement();

    const hasFacultyWidget = renderFacultyMyEvents();
    const hasCheckInWidget = renderPublicCheckInWidget();

    elements.sidePanel?.classList.toggle(
        "has-side-widget",
        hasFacultyWidget || hasCheckInWidget
    );
}

// Check-In and My Events sit at the top of the left column, above Upcoming Events.
function syncSideWidgetPlacement() {
    const widgetTarget = elements.leftColumn;

    if (!widgetTarget) {
        return;
    }

    getSideWidgets().forEach(widget => {
        if (widget.parentElement !== widgetTarget) {
            widgetTarget.insertBefore(widget, widgetTarget.querySelector(".upcoming-events"));
        }
    });
}

function syncSideWidgetMaxHeight() {
    const weekView = elements.weekViewWrapper?.closest(".week-view");
    const maxHeight = weekView?.offsetHeight || 0;
    const shouldUseWeekViewCap = window.matchMedia("(min-width: 721px)").matches;

    getSideWidgets().forEach(widget => {
        if (!shouldUseWeekViewCap || widget.hidden || maxHeight <= 0) {
            widget.style.removeProperty("--side-widget-max-height");
            return;
        }

        widget.style.setProperty("--side-widget-max-height", `${maxHeight}px`);
    });
}

function getSideWidgets() {
    return [
        elements.myEventsWidget,
        elements.checkInWidget
    ].filter(Boolean);
}

function renderFacultyMyEvents() {
    if (!elements.myEventsWidget || !elements.myEventsList) {
        return false;
    }

    const shouldShowMyEvents =
        isFacultyLoggedIn &&
        currentUser &&
        !isAdminUser(currentUser);

    elements.myEventsWidget.hidden = !shouldShowMyEvents;

    if (!shouldShowMyEvents) {
        elements.myEventsList.innerHTML = "";
        return false;
    }

    renderMyEvents({
        container: elements.myEventsList,
        currentUser,
        reservedEvents,
        cancelledEvents,
        attendees,
        view: myEventsView,
        onEditEvent: openFacultyReservationEditModal
    });

    return true;
}

function renderPublicCheckInWidget() {
    if (!elements.checkInWidget || !elements.checkInWidgetList) {
        return false;
    }

    const shouldShowCheckIn = !isFacultyLoggedIn;

    elements.checkInWidget.hidden = !shouldShowCheckIn;

    if (!shouldShowCheckIn) {
        elements.checkInWidgetList.innerHTML = "";
        return false;
    }

    renderCheckInEvents({
        container: elements.checkInWidgetList,
        dateLabel: elements.checkInWidgetDate,
        formatDate: formatSideWidgetDate,
        reservedEvents,
        openEventModal
    });

    return true;
}

function formatSideWidgetDate(date) {
    return date.toLocaleDateString([], {
        weekday: "long",
        month: "short",
        day: "numeric"
    });
}

function openCalendarEvent(reservation) {
    if (reservation.is_closure) {
        openUnavailableModal(reservation);
        return;
    }

    if (canCurrentUserEditReservation(reservation)) {
        openFacultyReservationEditModal(reservation);
        return;
    }

    openEventModal(reservation);
}

// Opens the event modal for the event id in a share link or event QR code (?eventID=)
function openLinkedEvent() {
    const linkedEventId = new URLSearchParams(window.location.search).get("eventID");
    const linkedEvent = linkedEventId &&
        reservedEvents.find(event => String(event.id) === linkedEventId);

    // A link to a deleted event just shows the calendar
    if (linkedEvent) {
        openEventModal(linkedEvent);
    }
}

// needs fixing
function basicTrapTabKey(event)
{
    if(event.key === "Tab")
    {
        event.preventDefault()
    }
} 

function openCalendarQRCodeModal() {
    elements.calendarQRCodeModalOverlay.classList.add("active");
    elements.calendarQRCodeModalOverlay.setAttribute("aria-hidden", "false");
    elements.calendarQRCodeModalOverlay.addEventListener("keydown", basicTrapTabKey);
    elements.calendarQRCodeModalCloseBtn.focus();
    generateCalendarQR();
    console.log(window.location.origin);
}

function generateCalendarQR()
{
    let qrInput = window.location.origin;
    let container = document.getElementById("calendarQRCode");

    container.innerHTML="";
    let qr = new QRCode(container,{
        text:qrInput,
        width:"300",
        height:"300",
        colorDark:"#000000",
        colorLight:"#ffffff",
    })
}

function closeCalendarQRCodeModal() {
    elements.calendarQRCodeModalOverlay.classList.remove("active");
    elements.calendarQRCodeModalOverlay.setAttribute("aria-hidden", "true");
    elements.calendarQRCodeBtn.focus();
}

async function openFacultyReservationEditModal(reservation) {
    if (!canCurrentUserEditReservation(reservation)) {
        return;
    }

    selectedFacultyReservation = reservation;

    document.getElementById("facultyReservationId").value = reservation.id ?? "";
    document.getElementById("facultyReservationHostUserId").value =
        reservation.host_user_id ?? reservation.host_user?.id ?? currentUser?.id ?? "";
    document.getElementById("facultyReservationTitle").value = reservation.title ?? "";
    renderEventTypeOptions(
        elements.facultyReservationType,
        eventTypes,
        { selectedValue: reservation.event_type ?? "" }
    );
    document.getElementById("facultyReservationDescription").value = reservation.description ?? "";
    facultyReservationTimePicker.setUnavailableRanges(
        reservedEvents
            .filter(existing => String(existing.id) !== String(reservation.id))
            .map(existing => ({ start: existing.start_time, end: existing.end_time }))
    );
    facultyReservationTimePicker.setRange(
        reservation.start_time,
        reservation.end_time
    );
    document.getElementById("facultyReservationDepartment").value = reservation.department ?? "";

    const accessValue = reservation.is_public ? "open" : "private";
    const accessInput = elements.facultyReservationForm.querySelector(
        `input[name="access"][value="${accessValue}"]`
    );

    if (accessInput) {
        accessInput.checked = true;
    }

    renderFacultyReservationAttendees(reservation);
    updateFacultyReservationSeriesDeleteButton(reservation);
    facultyReservationDeleteMenu.refresh();

    if (elements.facultyReservationDeleteMenuBtn && elements.facultyReservationCancelReservationBtn) {
        setCancelButtonLabels(
            elements.facultyReservationDeleteMenuBtn,
            elements.facultyReservationCancelReservationBtn,
            reservation,
            attendees
        );
    }

    const isCancelled = Boolean(reservation.cancelled_at);

    setReservationModalReadOnly(elements.facultyReservationModalOverlay, reservation.cancelled_at);
    setFacultyReservationStatus("");
    setFacultyReservationSubmitting(false);
    elements.facultyReservationModalOverlay.classList.add("active");
    elements.facultyReservationModalOverlay.setAttribute("aria-hidden", "false");
    
    // A cancelled reservation can't be edited, so there is no draft to keep
    if (!isCancelled) {
        await facultyReservationDraftAutosave.activate();
    }
}

function renderFacultyReservationAttendees(reservation) {
    renderEventAttendees({
        container: elements.facultyReservationAttendeesList,
        countElement: elements.facultyReservationAttendeesCount,
        event: reservation,
        attendees
    });
}

function updateFacultyReservationSeriesDeleteButton(reservation) {
    if (!elements.facultyReservationDeleteSeriesBtn) {
        return;
    }

    const seriesReservations = getReservationSeries(
        reservation,
        reservedEvents
    ).filter(seriesReservation => {
        return canCurrentUserEditReservation(seriesReservation);
    });

    elements.facultyReservationDeleteSeriesBtn.hidden =
        seriesReservations.length < 2;
}

function closeFacultyReservationEditModal({ flushDraft = true } = {}) {
    facultyReservationDeleteMenu.close();

    if (flushDraft) {
        facultyReservationDraftAutosave.deactivate({ flush: true });
    } else {
        facultyReservationDraftAutosave.deactivate();
    }

    blurFocusedElementInside(elements.facultyReservationModalOverlay);

    elements.facultyReservationModalOverlay.classList.remove("active");
    elements.facultyReservationModalOverlay.setAttribute("aria-hidden", "true");

    selectedFacultyReservation = null;
    setReservationModalReadOnly(elements.facultyReservationModalOverlay, null);
    elements.facultyReservationForm.reset();
    facultyReservationTimePicker.clear();
    updateFacultyReservationSeriesDeleteButton(null);
    setFacultyReservationStatus("");
    setFacultyReservationSubmitting(false);
    setFacultyReservationDeleting(false);
}

function generateQR()
{
    let qrInput = currentEventLink;
    let container = document.getElementById("qrCode");

    container.innerHTML="";
    let qr = new QRCode(container,{
        text:qrInput,
        width:"300",
        height:"300",
        colorDark:"#000000",
        colorLight:"#ffffff",
    })
}

function openQRCodeModal() {
    elements.qrModalOverlay.classList.add("open");
    elements.qrModalOverlay.setAttribute("aria-hidden", "false");
    elements.qrModalCloseBtn.focus();
    elements.qrModalOverlay.addEventListener("keydown", basicTrapTabKey);
    generateQR();
}

function closeQRCodeModal() {
    elements.qrModalOverlay.classList.remove("open");
    elements.qrModalOverlay.setAttribute("aria-hidden", "true");
    elements.qrCodeBtn.focus();
}

function openShareLinkModal() {
    elements.shareLinkModalOverlay.classList.add("open");
    elements.shareLinkModalOverlay.setAttribute("aria-hidden", "false");
    elements.shareLinkModalOverlay.addEventListener("keydown", basicTrapTabKey);
    elements.shareLinkModalCloseBtn.focus();
    elements.shareLinkValue.innerHTML = currentEventLink;
}

async function copyShareLink() {
    console.log("Copied Link");
    let copyText = elements.shareLinkValue.innerHTML;

    await navigator.clipboard.writeText(copyText);
    elements.copyShareLinkBtn.textContent = 'Copied!';
    setTimeout(() => elements.copyShareLinkBtn.textContent = 'Copy Link', 2000);
}

function closeShareLinkModal() {
    elements.shareLinkModalOverlay.classList.remove("open");
    elements.shareLinkModalOverlay.setAttribute("aria-hidden", "true");
    elements.shareLinkBtn.focus();
}

async function requestCloseFacultyReservationEditModal() {
    if (facultyReservationClosePromptOpen) {
        return;
    }

    facultyReservationClosePromptOpen = true;

    try {
        const canClose = await resolveFacultyReservationDraftExit();

        if (canClose) {
            closeFacultyReservationEditModal({ flushDraft: false });
        }
    } finally {
        facultyReservationClosePromptOpen = false;
    }
}

async function resolveFacultyReservationDraftExit() {
    if (!facultyReservationDraftAutosave.hasChanges()) {
        return true;
    }

    const draftAction = await showDraftExitPrompt();

    if (draftAction === "continue") {
        return false;
    }

    if (draftAction === "discard") {
        try {
            await facultyReservationDraftAutosave.discard();
            return true;
        } catch (error) {
            console.error("Could not delete reservation draft:", error);
            setFacultyReservationStatus("Could not delete the saved draft. Please try again.", "error");
            return false;
        }
    }

    try {
        await facultyReservationDraftAutosave.saveNow({ force: true });
        facultyReservationDraftAutosave.markClean();
        setFacultyReservationStatus("Draft saved.", "success");
        return true;
    } catch (error) {
        console.error("Could not save reservation draft before closing:", error);
        setFacultyReservationStatus("Could not save this draft. Please try again.", "error");
        return false;
    }
}

async function clearFacultyReservationForm() {
    clearReservationFormDraftFields(
        elements.facultyReservationForm,
        facultyReservationTimePicker,
        { preserveNames: ["id", "host_user_id"] }
    );
    try {
        await facultyReservationDraftAutosave.discard();
        facultyReservationDraftAutosave.markClean();
        setFacultyReservationStatus("Form cleared.", "success");
    } catch (error) {
        console.error("Could not delete reservation draft:", error);
        setFacultyReservationStatus("Form cleared, but the saved draft could not be deleted. Try Clear again.", "error");
    }
}

function blurFocusedElementInside(container) {
    if (container?.contains(document.activeElement)) {
        document.activeElement.blur();
    }
}

function setFacultyReservationStatus(message, statusType = "") {
    if (!elements.facultyReservationStatus) {
        return;
    }

    elements.facultyReservationStatus.textContent = message;
    elements.facultyReservationStatus.classList.toggle("error", statusType === "error");
    elements.facultyReservationStatus.classList.toggle("success", statusType === "success");
}

function setFacultyReservationSubmitting(isSubmitting) {
    if (!elements.facultyReservationSubmitBtn) {
        return;
    }

    elements.facultyReservationSubmitBtn.disabled = isSubmitting;
    elements.facultyReservationSubmitBtn.textContent = isSubmitting
        ? "Saving..."
        : "Save Changes";

    if (elements.facultyReservationCancelReservationBtn) {
        elements.facultyReservationCancelReservationBtn.disabled = isSubmitting;
    }

    if (elements.facultyReservationDeleteSeriesBtn) {
        elements.facultyReservationDeleteSeriesBtn.disabled = isSubmitting;
    }

    if (elements.facultyReservationDeleteMenuBtn) {
        elements.facultyReservationDeleteMenuBtn.disabled = isSubmitting;
    }

    if (isSubmitting) {
        facultyReservationDeleteMenu.close();
    }
}

function setFacultyReservationDeleting(isDeleting, deleteMode = "cancel") {
    if (!elements.facultyReservationCancelReservationBtn) {
        return;
    }

    elements.facultyReservationCancelReservationBtn.disabled = isDeleting;

    if (elements.facultyReservationDeleteSeriesBtn) {
        elements.facultyReservationDeleteSeriesBtn.disabled = isDeleting;
        elements.facultyReservationDeleteSeriesBtn.textContent = "Delete Recurring Series";
    }

    if (elements.facultyReservationDeleteMenuBtn) {
        elements.facultyReservationDeleteMenuBtn.disabled = isDeleting;
        elements.facultyReservationDeleteMenuBtn.textContent = getDeleteMenuLabel(
            isDeleting,
            deleteMode,
            elements.facultyReservationDeleteMenuBtn.dataset.idleLabel
        );
    }

    if (isDeleting) {
        facultyReservationDeleteMenu.close();
    }

    if (elements.facultyReservationSubmitBtn) {
        elements.facultyReservationSubmitBtn.disabled = isDeleting;
    }

    if (elements.facultyReservationCancelBtn) {
        elements.facultyReservationCancelBtn.disabled = isDeleting;
    }
}

async function handleFacultyReservationSubmit(event) {
    event.preventDefault();

    if (!selectedFacultyReservation || !canCurrentUserEditReservation(selectedFacultyReservation)) {
        return;
    }

    if (!elements.facultyReservationForm.reportValidity()) {
        return;
    }

    const formData = new FormData(elements.facultyReservationForm);
    const selectedTimeRanges = facultyReservationTimePicker.getRanges();

    if (selectedTimeRanges.length === 0) {
        setFacultyReservationStatus("Select at least one reservation time block.", "error");
        return;
    }

    const primaryRange = selectedTimeRanges[0];
    const recurrenceGroupId =
        selectedFacultyReservation.recurrence_group_id || null;
    const existingHostUser = selectedFacultyReservation.host_user || {};
    const hostUserId = formData.get("host_user_id") || existingHostUser.id || currentUser?.id;

    const reservationData = {
        ...selectedFacultyReservation,
        id: formData.get("id"),
        host_user_id: hostUserId,
        host_user: {
            ...existingHostUser,
            id: hostUserId,
            email: existingHostUser.email ?? currentUser?.email,
            first_name: existingHostUser.first_name ?? currentUser?.first_name,
            last_name: existingHostUser.last_name ?? currentUser?.last_name,
            role_name: existingHostUser.role_name ?? currentUser?.role_name,
            enabled: existingHostUser.enabled ?? currentUser?.enabled
        },
        start_time: primaryRange.start.toISOString(),
        end_time: primaryRange.end.toISOString(),
        event_type: formData.get("type"),
        description: formData.get("description"),
        title: formData.get("title"),
        department: formData.get("department"),
        is_public: formData.get("access") === "open",
        ...(recurrenceGroupId ? { recurrence_group_id: recurrenceGroupId } : {})
    };
    const additionalReservationData = selectedTimeRanges.slice(1).map(timeRange => {
        const additionalReservation = {
            ...reservationData,
            id: undefined,
            start_time: timeRange.start.toISOString(),
            end_time: timeRange.end.toISOString()
        };

        delete additionalReservation.id;
        return additionalReservation;
    });

    const validation = validateEditedReservations({
        reservationsToSave: [
            reservationData,
            ...additionalReservationData
        ],
        existingReservations: reservedEvents,
        selectedReservation: selectedFacultyReservation,
        users: currentUser ? [currentUser] : []
    });

    if (!validation.isValid) {
        setFacultyReservationStatus(validation.message, "error");
        return;
    }

    setFacultyReservationStatus("");
    setFacultyReservationSubmitting(true);

    try {
        const updatedReservation = await updateEvent(reservationData);
        const reservationToRender = updatedReservation || reservationData;
        const createdReservations = await createEvents(additionalReservationData, {
            existingReservations: reservedEvents,
            users: currentUser ? [currentUser] : []
        });

        reservedEvents = reservedEvents.map(reservation => {
            return String(reservation.id) === String(reservationToRender.id)
                ? reservationToRender
                : reservation;
        });
        reservedEvents.push(...createdReservations);

        sortReservedEvents(reservedEvents);
        renderAll();
        await discardDraftAfterReservationAction(facultyReservationDraftAutosave, "saved");
        closeFacultyReservationEditModal({ flushDraft: false });
    } catch (error) {
        console.error("Could not update reservation:", error);
        setFacultyReservationStatus(
            error.message || "Could not save reservation. Please try again.",
            "error"
        );
    } finally {
        setFacultyReservationSubmitting(false);
    }
}

async function handleFacultyReservationCancel() {
    if (!selectedFacultyReservation || !canCurrentUserEditReservation(selectedFacultyReservation)) {
        return;
    }

    const reservationTitle = selectedFacultyReservation.title || "this reservation";
    const willDelete = willCancelDelete(selectedFacultyReservation, attendees);
    const shouldCancel = window.confirm(getCancelConfirmMessage(reservationTitle, willDelete));

    if (!shouldCancel) {
        return;
    }

    setFacultyReservationStatus("");
    setFacultyReservationDeleting(true, willDelete ? "delete" : "cancel");

    try {
        const result = await cancelEvent(selectedFacultyReservation);

        await discardDraftAfterReservationAction(facultyReservationDraftAutosave, "cancelled");

        if (result?.outcome === "deleted") {
            removeReservations([selectedFacultyReservation], reservedEvents, attendees);
        } else {
            moveReservationToCancelled(
                selectedFacultyReservation,
                result?.cancelled_at ?? new Date().toISOString(),
                reservedEvents,
                cancelledEvents
            );
            sortReservedEvents(cancelledEvents);
        }

        closeFacultyReservationEditModal({ flushDraft: false });
        renderAll();
        openCancelResultModal(elements.cancelResultModalOverlay, reservationTitle, result?.outcome);
    } catch (error) {
        console.error("Could not cancel reservation:", error);
        setFacultyReservationStatus(
            error.message || "Could not cancel reservation. Please try again.",
            "error"
        );
    } finally {
        setFacultyReservationDeleting(false);
    }
}

async function handleFacultyReservationDeleteSeries() {
    if (!selectedFacultyReservation || !canCurrentUserEditReservation(selectedFacultyReservation)) {
        return;
    }

    const seriesReservations = getReservationSeries(
        selectedFacultyReservation,
        reservedEvents
    ).filter(reservation => {
        return canCurrentUserEditReservation(reservation);
    });

    if (seriesReservations.length < 2) {
        return;
    }

    const reservationTitle = selectedFacultyReservation.title || "this recurring reservation";
    const shouldDelete = window.confirm(
        `Delete all ${seriesReservations.length} reservations in "${reservationTitle}"? This cannot be undone.`
    );

    if (!shouldDelete) {
        return;
    }

    setFacultyReservationStatus("");
    setFacultyReservationDeleting(true, "series");

    try {
        await deleteReservationSeries(seriesReservations, reservedEvents);
        await discardDraftAfterReservationAction(facultyReservationDraftAutosave, "deleted");
        removeReservations(seriesReservations, reservedEvents, attendees);

        closeFacultyReservationEditModal({ flushDraft: false });
        renderAll();
    } catch (error) {
        console.error("Could not delete recurring reservation series:", error);
        setFacultyReservationStatus(
            error.message || "Could not delete recurring reservation series. Please try again.",
            "error"
        );
    } finally {
        setFacultyReservationDeleting(false);
    }
}

function isReservationOwnedByUser(reservation, user) {
    const reservationHostId =
        reservation.host_user_id ??
        reservation.host_user?.id;

    if (
        reservationHostId !== undefined &&
        user.id !== undefined &&
        String(reservationHostId) === String(user.id)
    ) {
        return true;
    }

    const reservationHostEmail = reservation.host_user?.email;

    return (
        reservationHostEmail &&
        user.email &&
        reservationHostEmail.toLowerCase() === user.email.toLowerCase()
    );
}

function canCurrentUserEditReservation(reservation) {
    if (!isFacultyLoggedIn || !currentUser || reservation.is_closure) {
        return false;
    }

    if (isCurrentSessionAdmin()) {
        return true;
    }

    return currentUser && isReservationOwnedByUser(reservation, currentUser);
}

function formatDateTimeLocalValue(value) {
    if (!value) {
        return "";
    }

    const date = new Date(value);

    if (Number.isNaN(date.getTime())) {
        return "";
    }

    const offsetDate = new Date(
        date.getTime() - (date.getTimezoneOffset() * 60000)
    );

    return offsetDate.toISOString().slice(0, 16);
}

function updateCreateReservationButtonState() {
    if (!elements.openReservationModalBtn) {
        return;
    }

    const currentUserDisabled = currentUser?.enabled === false;

    elements.openReservationModalBtn.disabled = !isFacultyLoggedIn || currentUserDisabled;
    elements.openReservationModalBtn.title = !isFacultyLoggedIn
        ? "Faculty login required"
        : currentUserDisabled
            ? "This user is disabled and cannot create reservations"
            : "";
}

function updateAdminDashboardButtonState() {
    if (!elements.adminDashboardBtn) {
        return;
    }

    elements.adminDashboardBtn.hidden = !isCurrentSessionAdmin();
}

function renderCurrentUserIdentity() {
    if (!elements.navUserIdentity) {
        return;
    }

    const shouldShowUser =
        isFacultyLoggedIn &&
        currentUser &&
        !isAdminUser(currentUser);

    elements.navUserIdentity.hidden = !shouldShowUser;

    if (!shouldShowUser) {
        return;
    }

    const userName = getUserFullName(currentUser);

    elements.navUserName.textContent = userName;
    elements.navUserInitials.textContent = getUserInitials(currentUser);
    elements.navUserIdentity.setAttribute(
        "aria-label",
        `Signed in as ${userName}`
    );
}

function getUserFullName(user) {
    return `${user.first_name || ""} ${user.last_name || ""}`.trim() || user.email || "Signed-in user";
}

function getUserInitials(user) {
    const nameParts = [
        user.first_name,
        user.last_name
    ].filter(Boolean);

    if (nameParts.length > 0) {
        return nameParts
            .map(namePart => namePart.trim().charAt(0))
            .join("")
            .slice(0, 2)
            .toUpperCase();
    }

    return (user.email || "U").charAt(0).toUpperCase();
}

function isCurrentSessionAdmin() {
    return currentUserRole.toLowerCase() === "admin";
}

function isAdminUser(user) {
    return getUserRoleName(user).toLowerCase() === "admin";
}

function getUserRoleName(user) {
    return user.role_name || user.role || user.user_roles?.name || "";
}

// Starts event listeners for button and modal interactivity
function bindEvents() {
    elements.prevWeekBtn.addEventListener(
        "click",
        () => moveSelectedDateByDays(-7)
    );

    elements.nextWeekBtn.addEventListener(
        "click",
        () => moveSelectedDateByDays(7)
    );

    elements.myEventsToggle?.addEventListener("click", event => {
        const button = event.target.closest("[data-view]");

        if (!button) {
            return;
        }

        myEventsView = button.dataset.view;
        elements.myEventsToggle.querySelectorAll("[data-view]").forEach(viewButton => {
            viewButton.setAttribute("aria-pressed", String(viewButton === button));
        });
        renderFacultyMyEvents();
        // A new list starts at its top, not where the other one was scrolled to
        elements.myEventsList.scrollTop = 0;
    });

    elements.modalCloseBtn.addEventListener(
        "click",
        closeEventModal
    );

    if (
        elements.calendarQRCodeBtn &&
        elements.calendarQRCodeModalOverlay &&
        elements.calendarQRCodeModalCloseBtn
    ) {
        elements.calendarQRCodeBtn.addEventListener("click", openCalendarQRCodeModal);
        elements.calendarQRCodeModalCloseBtn.addEventListener("click", closeCalendarQRCodeModal);
        bindBackdropClose(elements.calendarQRCodeModalOverlay, closeCalendarQRCodeModal);
    }

    elements.unavailableModalCloseBtn.addEventListener(
        "click",
        closeUnavailableModal
    );

    elements.facultyReservationModalCloseBtn.addEventListener(
        "click",
        requestCloseFacultyReservationEditModal
    );

    if (elements.qrCodeBtn && elements.qrModalOverlay && elements.qrModalCloseBtn) {
        elements.qrCodeBtn.addEventListener("click", openQRCodeModal);
        elements.qrModalCloseBtn.addEventListener("click", closeQRCodeModal);
        bindBackdropClose(elements.qrModalOverlay, closeQRCodeModal);
    }

    if (elements.shareLinkBtn && elements.shareLinkModalOverlay && elements.shareLinkModalCloseBtn) {
        elements.shareLinkBtn.addEventListener("click", openShareLinkModal);
        elements.shareLinkModalCloseBtn.addEventListener("click", closeShareLinkModal);
        elements.copyShareLinkBtn.addEventListener("click", copyShareLink);
        bindBackdropClose(elements.shareLinkModalOverlay, closeShareLinkModal);
    }

    elements.facultyReservationCancelBtn.addEventListener(
        "click",
        requestCloseFacultyReservationEditModal
    );

    if (elements.facultyReservationClearBtn) {
        elements.facultyReservationClearBtn.addEventListener(
            "click",
            clearFacultyReservationForm
        );
    }

    if (elements.facultyReservationCancelReservationBtn) {
        elements.facultyReservationCancelReservationBtn.addEventListener(
            "click",
            handleFacultyReservationCancel
        );
    }

    if (elements.facultyReservationDeleteSeriesBtn) {
        elements.facultyReservationDeleteSeriesBtn.addEventListener(
            "click",
            handleFacultyReservationDeleteSeries
        );
    }

    elements.facultyReservationForm.addEventListener(
        "submit",
        handleFacultyReservationSubmit
    );

    window.addEventListener(
        "reservation:created",
        handleReservationCreated
    );

    window.addEventListener("resize", syncSideWidgetMaxHeight);

    // Allows event modal to be closed by clicking background
    bindBackdropClose(elements.eventModalOverlay, closeEventModal);
    bindBackdropClose(elements.unavailableModalOverlay, closeUnavailableModal);
    bindCancelResultModal(elements.cancelResultModalOverlay);
    bindBackdropClose(
        elements.facultyReservationModalOverlay,
        requestCloseFacultyReservationEditModal
    );

    // Allows event modal to be closed with escape key
    document.addEventListener(
        "keydown",
        event => {
            if (
                event.key === "Escape" &&
                elements.calendarQRCodeModalOverlay.classList.contains("active")
            ) {
                closeCalendarQRCodeModal();
            }

            if (
                event.key === "Escape" &&
                elements.qrModalOverlay.classList.contains("open")
            ) {
                closeQRCodeModal();
                return;
            }

            if (
                event.key === "Escape" &&
                elements.shareLinkModalOverlay.classList.contains("open")
            ) {
                closeShareLinkModal();
                return;
            }

            if (
                event.key === "Escape" &&
                elements.eventModalOverlay.classList.contains("active")
            ) {
                closeEventModal();
            }

            if (
                event.key === "Escape" &&
                elements.unavailableModalOverlay.classList.contains("active")
            ) {
                closeUnavailableModal();
            }

            if (
                event.key === "Escape" &&
                elements.facultyReservationModalOverlay.classList.contains("active")
            ) {
                requestCloseFacultyReservationEditModal();
            }
        }
    );

    if (elements.loginBtn) {
        elements.loginBtn.textContent = isFacultyLoggedIn ? "Log Out" : "Faculty/Admin Login";

        elements.loginBtn.addEventListener(
            "click",
            async () => {
                if (isFacultyLoggedIn) {
                    try {
                        await logoutUser();
                    } catch (error) {
                        console.error("Could not log out on backend:", error);
                    }

                    sessionStorage.removeItem("adminLoggedIn");
                    sessionStorage.removeItem("facultyLoggedIn");
                    sessionStorage.removeItem("currentUserId");
                    sessionStorage.removeItem("currentUserEmail");
                    sessionStorage.removeItem("currentUserRole");

                    window.location.href = "index.html";
                    return;
                }

                window.location.href = "login.html";
            }
        );
    }
    elements.mapLinkBtnDesktop.addEventListener(
                "click",
                event => {
                    window.open('https://www.openstreetmap.org/directions?from=&to=32.803353%2C-117.170284#map=19/32.803827/-117.170100', '_blank', 'noopener,noreferrer');
                }
            );
    elements.mapLinkBtnMobile.addEventListener(
                "click",
                event => {
                    window.open('https://www.openstreetmap.org/directions?from=&to=32.803353%2C-117.170284#map=19/32.803827/-117.170100', '_blank', 'noopener,noreferrer');
                }
            );

    
}

function init() {
    if (appInitialized) {
        return;
    }

    appInitialized = true;

    syncCalendarToSelectedDate();

    bindEvents();

    renderAll();
    window.setInterval(() => {
        updateCurrentTimeIndicator(elements.weekViewWrapper);
    }, 60_000);
}

init();
loadEvents();
