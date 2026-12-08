// With a single option there is nothing to choose, so the trigger runs it directly and acts as a
// plain button. Call refresh() after showing or hiding an option.
export function createActionMenu({ trigger, menu }) {
    if (!trigger || !menu) {
        return {
            close() {},
            refresh() {}
        };
    }

    const container = trigger.closest(".reservation-delete-menu");

    function getVisibleItems() {
        return Array.from(menu.querySelectorAll('[role="menuitem"]')).filter(item => !item.hidden);
    }

    function getAvailableItems() {
        return getVisibleItems().filter(item => !item.disabled);
    }

    function hasChoice() {
        return getVisibleItems().length > 1;
    }

    function close({ restoreFocus = false } = {}) {
        menu.hidden = true;

        if (trigger.hasAttribute("aria-haspopup")) {
            trigger.setAttribute("aria-expanded", "false");
        }

        if (restoreFocus) {
            trigger.focus();
        }
    }

    function positionMenu() {
        const triggerRect = trigger.getBoundingClientRect();
        const menuRect = menu.getBoundingClientRect();
        const viewportPadding = 8;
        const menuGap = 7;
        const left = Math.min(
            Math.max(triggerRect.left, viewportPadding),
            window.innerWidth - menuRect.width - viewportPadding
        );
        const topAbove = triggerRect.top - menuRect.height - menuGap;
        const top = topAbove >= viewportPadding
            ? topAbove
            : triggerRect.bottom + menuGap;

        menu.style.left = `${left}px`;
        menu.style.top = `${top}px`;
    }

    function open() {
        if (trigger.disabled) {
            return;
        }

        menu.hidden = false;
        trigger.setAttribute("aria-expanded", "true");
        positionMenu();
        getAvailableItems()[0]?.focus();
    }

    function refresh() {
        close();

        if (hasChoice()) {
            trigger.setAttribute("aria-haspopup", "menu");
            trigger.setAttribute("aria-controls", menu.id);
            trigger.setAttribute("aria-expanded", "false");
        } else {
            trigger.removeAttribute("aria-haspopup");
            trigger.removeAttribute("aria-controls");
            trigger.removeAttribute("aria-expanded");
        }
    }

    trigger.addEventListener("click", event => {
        event.stopPropagation();

        if (!hasChoice()) {
            getAvailableItems()[0]?.click();
            return;
        }

        if (menu.hidden) {
            open();
        } else {
            close({ restoreFocus: true });
        }
    });

    menu.addEventListener("click", event => {
        if (event.target.closest('[role="menuitem"]')) {
            close();
        }
    }, true);

    menu.addEventListener("keydown", event => {
        const items = getAvailableItems();
        const currentIndex = items.indexOf(document.activeElement);

        if (event.key === "ArrowDown" || event.key === "ArrowUp") {
            if (items.length === 0) {
                return;
            }

            event.preventDefault();
            const direction = event.key === "ArrowDown" ? 1 : -1;
            const nextIndex = (currentIndex + direction + items.length) % items.length;
            items[nextIndex]?.focus();
        }
    });

    document.addEventListener("click", event => {
        if (!menu.hidden && !container?.contains(event.target)) {
            close();
        }
    });

    document.addEventListener("keydown", event => {
        if (event.key === "Escape" && !menu.hidden) {
            event.preventDefault();
            event.stopImmediatePropagation();
            close({ restoreFocus: true });
        }
    }, true);

    window.addEventListener("resize", close);
    document.addEventListener("scroll", () => {
        if (!menu.hidden) {
            positionMenu();
        }
    }, true);

    refresh();

    return { close, refresh };
}
