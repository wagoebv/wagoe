/**
 * Stitch Admin - Keyboard Shortcuts
 *
 * Global shortcuts:
 *   g h  - Go home (<meta name="wagoe-home">, else /web/dashboard)
 *   g u  - Go to Users (/web/admin/user)
 *
 * Context shortcuts:
 *   n    - New/Create (in list view)
 *   e    - Edit (in detail view)
 *   /    - Focus search
 *   Esc  - Close modal/cancel edit
 */

(function() {
  'use strict';

  // Shortcut state
  let pendingPrefix = null;
  let prefixTimeout = null;

  // The fields '/' jumps to
  const SEARCH_SELECTOR =
    'input[type="search"], input[name="search"], input[name="q"], .search-input, #search';

  // The layout writes the configured home into <meta name="wagoe-home">
  const HOME = (document.querySelector('meta[name="wagoe-home"]') || {}).content || '/web/dashboard';

  // Configuration
  const SHORTCUTS = {
    // Go-to shortcuts (two-key combos: g + key)
    goto: {
      'h': HOME,                   // g h -> Home
      'u': '/web/admin/user'       // g u -> Users (entity name is singular)
    },

    // Single-key shortcuts
    single: {
      'n': handleNew,
      'e': handleEdit,
      '/': handleSearch,
      'Escape': handleEscape,
      // List rows (admin-ux.js): move, open, select
      'j': function () { return rowAction('moveRow', 1); },
      'k': function () { return rowAction('moveRow', -1); },
      'o': function () { return rowAction('openCursorRow'); },
      'Enter': handleEnter,
      'PageDown': function () { return rowAction('turnPage', 'next'); },
      'PageUp': function () { return rowAction('turnPage', 'prev'); },
      'x': function () { return rowAction('toggleCursorRow'); },
      'f': function () { return rowAction('openFilters'); },
      'i': function () { return rowAction('inlineEditCursorRow'); },
      'v': toggleViewMenu,
      // 1–9: the list's saved filter of that number (BOU-1178)
      '1': savedFilter, '2': savedFilter, '3': savedFilter, '4': savedFilter, '5': savedFilter,
      '6': savedFilter, '7': savedFilter, '8': savedFilter, '9': savedFilter,
      'u': handleUpToList,
      // Previous / next record of the list, on a detail or edit page
      '[': function () { return clickIfThere('[data-nav="prev"]'); },
      ']': function () { return clickIfThere('[data-nav="next"]'); },
      // Close the drawer, then clear the selection. Esc does the same, but in
      // a full-screen browser Esc is the browser's: it leaves full screen.
      'q': closeOrClear
    }
  };

  /**
   * Open the list's saved filter numbered by the key pressed
   */
  function savedFilter(event) {
    return clickIfThere('.saved-filters a[data-saved-filter="' + event.key + '"]');
  }

  /**
   * Open or close a list's view menu (density, columns); open, focus its first choice
   */
  function toggleViewMenu() {
    const menu = document.querySelector('details.view-menu');
    if (!menu) return false;
    menu.open = !menu.open;
    const first = menu.open && menu.querySelector('input');
    if (first) first.focus();
    return true;
  }

  // Inputs that take typed text. A checkbox, radio or colour picker someone
  // clicked does not, so the shortcuts stay on there (BOU-1205).
  const TEXT_INPUT_TYPES = /^(text|search|email|url|tel|password|number|date|datetime-local|month|week|time)$/;

  /**
   * Check if focus is where typing goes: a text input, textarea or select
   */
  function isInputFocused() {
    const active = document.activeElement;
    if (!active) return false;

    // An inline cell editor owns its keys, a checkbox one too
    if (active.closest('form.inline-edit-form')) return true;

    const tagName = active.tagName.toLowerCase();
    if (tagName === 'input') return TEXT_INPUT_TYPES.test(active.type || 'text');
    if (tagName === 'textarea' || tagName === 'select') return true;

    // Also check contenteditable
    return active.isContentEditable;
  }

  /**
   * Navigate to URL
   */
  function navigateTo(url) {
    if (url && window.location.pathname !== url) {
      window.location.href = url;
    }
  }

  /**
   * Handle 'n' - New/Create
   * Clicks the first "Create" or "New" button found
   */
  function handleNew() {
    // Look for create button in toolbar
    const createBtn = document.querySelector(
      '.page-header-compact .button.primary, ' +
      '.toolbar .button.primary, ' +
      'a[href*="/new"], ' +
      'button[data-action="create"]'
    );

    if (createBtn) {
      createBtn.click();
      return true;
    }
    return false;
  }

  /**
   * A list-row action from admin-ux.js, when it is loaded
   */
  function rowAction(name, arg) {
    const ux = window.AdminUX;
    return Boolean(ux && ux[name] && ux[name](arg));
  }

  /**
   * Close the record drawer, else clear the row selection
   */
  function closeOrClear() {
    if (window.AdminUX && window.AdminUX.closeDrawer && window.AdminUX.closeDrawer()) {
      return true;
    }
    if (document.querySelector('.bulk-bar:not([style*="display: none"])')) {
      window.dispatchEvent(new CustomEvent('bulk-clear'));
      return true;
    }
    return false;
  }

  /**
   * Whether the browser is full screen: the Fullscreen API, or a window that
   * fills the screen (macOS full screen, F11), which no API reports
   */
  function isFullScreen() {
    return Boolean(document.fullscreenElement) ||
      (window.innerHeight >= window.screen.height && window.innerWidth >= window.screen.width);
  }

  function clickIfThere(selector) {
    const el = document.querySelector(selector);
    if (!el) return false;
    el.click();
    return true;
  }

  /**
   * Handle 'u' - up to the list a detail or edit page came from (the list
   * with its filters and page, via the breadcrumb). Unsaved changes still
   * ask first: the form's leave-page warning catches it.
   */
  function handleUpToList() {
    const link = document.querySelector('[data-action="list"], .page-breadcrumbs a:last-of-type');
    if (!link || !link.getAttribute('href')) return false;
    link.click();
    return true;
  }

  // The link or button a click left focused, such as the theme toggle. Enter
  // there opens the cursor row rather than clicking it again (BOU-1205).
  let clickedControl = null;

  /**
   * Handle Enter - open the cursor row, unless Enter means something already:
   * a link or button reached with the keyboard
   */
  function handleEnter() {
    const el = document.activeElement;
    const control = el && el.closest('a, button, summary');
    if (control) {
      // Only with a row to open, and not in the drawer, whose arrows step on
      if (control !== clickedControl || control.closest('#record-drawer') ||
          !document.querySelector('tr.row-cursor')) return false;
      control.blur();
    }
    return rowAction('openCursorRow');
  }

  /**
   * Handle 'e' - Edit
   * Clicks the Edit button in detail view
   */
  function handleEdit() {
    const editBtn = document.querySelector(
      '#record-drawer [data-action="edit"], ' +
      '.detail-actions .button[data-action="edit"], ' +
      'a[href*="/edit"], ' +
      'button[data-action="edit"]'
    );

    if (editBtn) {
      editBtn.click();
      return true;
    }
    // On a list without a drawer open: the row the cursor is on
    return rowAction('editCursorRow');
  }

  /**
   * Handle '/' - Focus search
   */
  function handleSearch() {
    const searchInput = document.querySelector(SEARCH_SELECTOR);

    if (searchInput) {
      searchInput.focus();
      searchInput.select();
      return true;
    }
    return false;
  }

  /**
   * Handle Escape - Close modal or cancel
   */
  function handleEscape() {
    // The small-screen drawer covers everything else, so it closes first
    const sidebar = window.Alpine && window.Alpine.store('sidebar');
    if (sidebar && sidebar.mobileOpen) {
      sidebar.closeMobile();
      return true;
    }

    // An open view menu ('v') closes, focus back on its button
    const viewMenu = document.querySelector('details.view-menu[open]');
    if (viewMenu) {
      viewMenu.open = false;
      const summary = viewMenu.querySelector('summary');
      if (summary) summary.focus();
      return true;
    }

    // First Esc gives the keys back wherever typing took them, as the hints
    // promise (BOU-1206): an inline cell edit is cancelled, any other field
    // blurred with what was typed kept. Also in full screen.
    const active = document.activeElement;
    const inline = active && active.closest && active.closest('form.inline-edit-form');
    const cancel = inline && (inline.querySelector('.inline-cancel') || document.querySelector('.inline-cancel'));
    if (cancel) {
      cancel.click();
      return true;
    }
    if (isInputFocused()) {
      active.blur();
      return true;
    }

    // Close the record drawer, then clear a row selection — unless the
    // browser is full screen, where Esc already leaves full screen and doing
    // both at once surprises (q does it there)
    if (!isFullScreen() && closeOrClear()) {
      return true;
    }

    // Cancel inline edit
    const cancelBtn = document.querySelector('.inline-cancel');
    if (cancelBtn) {
      cancelBtn.click();
      return true;
    }

    return false;
  }

  /**
   * Clear pending prefix state
   */
  function clearPrefix() {
    pendingPrefix = null;
    if (prefixTimeout) {
      clearTimeout(prefixTimeout);
      prefixTimeout = null;
    }
  }

  /**
   * Main keyboard handler
   */
  function handleKeydown(event) {
    // A modal <dialog> owns the keyboard, Esc included
    if (document.querySelector('dialog:modal')) return;

    const key = event.key.toLowerCase();

    // Debug logging (remove in production)
    if (window.stitch && window.stitch.debug) {
      console.log('[Stitch] Key pressed:', event.key, '| Lowercased:', key, '| Pending prefix:', pendingPrefix);
      console.log('[Stitch] Input focused:', isInputFocused(), '| Modifiers: ctrl=', event.ctrlKey, 'meta=', event.metaKey, 'alt=', event.altKey);
    }

    // Enter or ↓ in a list's search: the search already ran as you typed, so
    // leave the field for the results. ↓ lands on the first row, Enter keeps a
    // cursor it finds (BOU-1205). Not in a combobox, whose ↓ is its own.
    if ((event.key === 'Enter' || event.key === 'ArrowDown') && document.activeElement &&
        document.activeElement.matches(SEARCH_SELECTOR) &&
        !document.activeElement.matches('[role="combobox"], [aria-controls]') &&
        !event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey) {
      const hasRows = Boolean(document.querySelector('tr.clickable-row'));
      if (event.key === 'ArrowDown' && !hasRows) return;
      if (event.key === 'ArrowDown') event.preventDefault();
      document.activeElement.blur();
      if (hasRows && (event.key === 'ArrowDown' || !document.querySelector('tr.row-cursor'))) {
        rowAction('firstRow');
      }
      return;
    }

    // ⌥↑ / ⌥↓: previous / next record, also from inside a field (the edit
    // page starts there). Not in a textarea (paragraph jump) or a select
    // (Alt+↓ opens it on Windows and Linux).
    if (event.altKey && !event.metaKey && !event.ctrlKey && !event.shiftKey &&
        (event.key === 'ArrowUp' || event.key === 'ArrowDown') &&
        !(document.activeElement && /^(TEXTAREA|SELECT)$/.test(document.activeElement.tagName))) {
      if (clickIfThere(event.key === 'ArrowUp' ? '[data-nav="prev"]' : '[data-nav="next"]')) {
        event.preventDefault();
        return;
      }
    }

    // Don't handle if in input (except Escape)
    if (isInputFocused() && event.key !== 'Escape') {
      if (window.stitch && window.stitch.debug) {
        console.log('[Stitch] Skipping - input is focused');
      }
      return;
    }

    // Don't handle if modifier keys (except for our shortcuts)
    if (event.ctrlKey || event.metaKey || event.altKey) {
      if (window.stitch && window.stitch.debug) {
        console.log('[Stitch] Skipping - modifier key held');
      }
      return;
    }

    // Handle pending 'g' prefix
    if (pendingPrefix === 'g') {
      clearPrefix();

      const url = SHORTCUTS.goto[key];
      if (url) {
        if (window.stitch && window.stitch.debug) {
          console.log('[Stitch] Executing: g', key, '-> navigate to', url);
        }
        event.preventDefault();
        navigateTo(url);
        return;
      } else {
        if (window.stitch && window.stitch.debug) {
          console.log('[Stitch] No goto shortcut for g', key);
        }
      }
    }

    // Start 'g' prefix
    if (key === 'g' && !pendingPrefix) {
      if (window.stitch && window.stitch.debug) {
        console.log('[Stitch] Prefix "g" started - waiting for next key...');
      }
      event.preventDefault();
      pendingPrefix = 'g';

      // Clear after 1 second
      prefixTimeout = setTimeout(function() {
        if (window.stitch && window.stitch.debug) {
          console.log('[Stitch] Prefix "g" timed out');
        }
        clearPrefix();
      }, 1000);
      return;
    }

    // Handle single-key shortcuts
    const handler = SHORTCUTS.single[event.key] || SHORTCUTS.single[key];
    if (handler) {
      if (window.stitch && window.stitch.debug) {
        console.log('[Stitch] Executing single-key shortcut:', key);
      }
      const handled = handler(event);
      if (handled) {
        event.preventDefault();
      }
    }
  }

  /**
   * Show keyboard shortcuts help (optional)
   */
  function showHelp() {
    console.log('%c Keyboard Shortcuts ', 'background: #0891b2; color: white; padding: 4px 8px; border-radius: 4px;');
    console.log('g h  - Go home (' + HOME + ')');
    console.log('g u  - Go to Users (/web/admin/user)');
    console.log('n    - New/Create');
    console.log('e    - Edit');
    console.log('/    - Focus search');
    console.log('j k  - Next / previous row (the drawer follows)');
    console.log('PgDn PgUp - Next / previous page (j / k also cross the edge)');
    console.log('o ↵  - Open the row');
    console.log('x    - Select the row');
    console.log('f    - Filters');
    console.log('i    - Edit the row\'s first cell in place; Tab saves and edits the next');
    console.log('v    - View: density and columns, kept for you');
    console.log('1–9  - Open that saved filter of the list');
    console.log('u    - Up to the list (from a detail or edit page)');
    console.log('[ ]  - Previous / next record of that list');
    console.log('⌘↵   - Save and back to the list');
    console.log('q    - Close the drawer / clear the selection (also Esc, outside full screen)');
    console.log('Esc  - Close/Cancel');
  }

  /**
   * Initialize keyboard shortcuts
   */
  function init() {
    document.addEventListener('keydown', handleKeydown);
    // Whether typing has the keys off, on <html>, for the key hints' CSS
    // (BOU-1206). After the event, once: focusout runs before focus has moved
    // on, and a swap, a history restore or a removed drawer can take a
    // focused field away without one, so each key checks again too.
    let markPending = false;
    const markPaused = function () {
      if (markPending) return;
      markPending = true;
      setTimeout(function () {
        markPending = false;
        document.documentElement.toggleAttribute('data-keys-paused', isInputFocused());
      }, 0);
    };
    ['focusin', 'focusout', 'keydown', 'htmx:afterSwap', 'htmx:historyRestore'].forEach(function (type) {
      document.addEventListener(type, markPaused);
    });
    markPaused(); // a field the browser focused before this script ran
    document.addEventListener('pointerdown', function (event) {
      clickedControl = event.target.closest ? event.target.closest('a, button, summary') : null;
    }, true);
    // Tab moves focus by keyboard: what it lands on keeps its own Enter
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Tab') clickedControl = null;
    }, true);

    // Expose help function and enable debugging
    window.stitch = window.stitch || {};
    window.stitch.debug = false;
    window.stitch.shortcuts = {
      help: showHelp,
      config: SHORTCUTS,
      test: function() {
        console.log('Keyboard shortcuts test - navigating to dashboard...');
        navigateTo(HOME);
      }
    };

    // Log initialization
    console.log('%c Stitch Keyboard Shortcuts loaded ', 'background: #0891b2; color: white; padding: 2px 6px; border-radius: 3px;');
    console.log('Type stitch.shortcuts.help() for available shortcuts');
    console.log('Debug mode enabled - key presses will be logged to console');
  }

  // Initialize when DOM is ready
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
