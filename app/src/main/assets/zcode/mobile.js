/*
 * ZCode 3.17.1 手机端交互适配。
 *
 * 只操作页面自己的 DOM（稳定 data-testid / data-*），不改登录、模型调用、消息发送、
 * Agent 工具与会话存储。脚本由原生 addDocumentStartJavaScript 限制在
 * http://127.0.0.1:3030 单一来源注入；其他网页拿不到本脚本，也拿不到原生接口。
 */
(function () {
  'use strict';
  if (window.__dshaZcodeUiInstalled) {
    if (window.__dshaZcodeRefresh) window.__dshaZcodeRefresh();
    return;
  }
  window.__dshaZcodeUiInstalled = true;

  var VERSION = '3.17.1';
  var PHONE_QUERY =
    '(max-width: 720px), (max-width: 900px) and (max-height: 520px)';
  var zh = /^zh/i.test(
    (document.documentElement && document.documentElement.lang) ||
      navigator.language ||
      ''
  );
  var labels = {
    menu: zh ? '会话列表' : 'Sessions',
    model: zh ? '选择模型' : 'Choose model',
    workspace: zh ? '工作台' : 'Workspace'
  };

  function phone() {
    try {
      return window.matchMedia(PHONE_QUERY).matches;
    } catch (error) {
      return window.innerWidth <= 720;
    }
  }

  function installStyle() {
    var css = window.__DSHA_ZCODE_CSS__ || '';
    var style = document.getElementById('dsha-zcode-style');
    if (!style) {
      style = document.createElement('style');
      style.id = 'dsha-zcode-style';
      style.textContent = css;
    }
    var head = document.head || document.documentElement;
    if (head && style.parentNode !== head) head.appendChild(style);
  }

  function applyMode() {
    var isPhone = phone();
    var html = document.documentElement;
    if (!html) return isPhone;
    html.classList.toggle('dsha-zc-phone', isPhone);
    html.classList.toggle('dsha-zc-wide', !isPhone);
    if (!isPhone) html.classList.remove('dsha-zc-drawer-open');
    return isPhone;
  }

  // 尽可能早地应用手机类，避免首屏先按桌面宽度绘制再跳变。
  // 文档起始注入时 documentElement 可能还没创建；此时交给 DOMContentLoaded 的 boot。
  try {
    installStyle();
    applyMode();
  } catch (error) {
    // 继续等待 DOM 就绪，不能让早期样式失败阻断后续交互适配。
  }

  function $(selector, root) {
    return (root || document).querySelector(selector);
  }

  function textOf(node) {
    if (!node) return '';
    return (node.innerText || node.textContent || '').trim();
  }

  function post(message) {
    try {
      if (
        window.DshaZcode &&
        typeof window.DshaZcode.postMessage === 'function'
      ) {
        window.DshaZcode.postMessage(JSON.stringify(message));
      }
    } catch (error) {
      // 页面没有原生监听器时保持静默：适配脚本不能因为诊断通道失败而中断。
    }
  }

  /*
   * 键盘策略：原生层负责收缩 WebView（WindowInsets 里的 IME 高度），网页层只记录
   * 状态、不再叠加一份 padding。只有检测到原生没有收缩（visualViewport 明显小于
   * 布局视口）时，才用 --dsha-zc-ime-fallback 兜底，避免两层重复加高。
   */
  var nativeIme = 0;

  function setIme(heightPx) {
    nativeIme = Math.max(0, Math.round(heightPx || 0));
    var html = document.documentElement;
    if (!html) return;
    html.style.setProperty('--dsha-zc-native-ime', nativeIme + 'px');
    html.classList.toggle('dsha-zc-ime-open', nativeIme > 0);
    if (nativeIme > 0) closeDrawer();
    syncImeFallback();
  }

  function syncImeFallback() {
    var html = document.documentElement;
    if (!html) return;
    var vv = window.visualViewport;
    var hidden = 0;
    if (vv && window.innerHeight) {
      hidden = Math.round(window.innerHeight - vv.height - (vv.offsetTop || 0));
    }
    var fallback = nativeIme > 0 || hidden < 120 ? 0 : hidden;
    html.style.setProperty('--dsha-zc-ime-fallback', fallback + 'px');
    html.classList.toggle('dsha-zc-ime-fallback', fallback > 0);
  }

  window.__dshaZcodeSetIme = setIme;

  /*
   * 附件下载：ZCode 用 <a download href="blob:..."> 导出文件，Android WebView 不会为
   * blob 触发 DownloadListener。这里只接管这一种点击，交给原生保存到用户选择的位置；
   * 普通 http 下载仍走原生 DownloadListener。
   */
  var MAX_BLOB_BYTES = 24 * 1024 * 1024;

  function blobDownload(event) {
    var node = event.target;
    if (!node || !node.closest) return;
    var link = node.closest('a[href^="blob:"]');
    if (!link) return;
    event.preventDefault();
    event.stopPropagation();
    var name = link.getAttribute('download') || 'zcode-file';
    fetch(link.href)
      .then(function (response) {
        return response.blob();
      })
      .then(function (blob) {
        if (blob.size > MAX_BLOB_BYTES) {
          post({ type: 'blob-download', status: 'too-large', size: blob.size });
          return;
        }
        var reader = new FileReader();
        reader.onload = function () {
          var data = String(reader.result || '');
          var comma = data.indexOf(',');
          post({
            type: 'blob-download',
            status: 'ok',
            name: name,
            mime: blob.type || 'application/octet-stream',
            data: comma >= 0 ? data.slice(comma + 1) : ''
          });
        };
        reader.onerror = function () {
          post({ type: 'blob-download', status: 'read-failed' });
        };
        reader.readAsDataURL(blob);
      })
      .catch(function () {
        post({ type: 'blob-download', status: 'fetch-failed' });
      });
  }

  function structure() {
    var root = document.getElementById('root');
    var shell = $('[data-testid="sidebar"]');
    var composer = $('[data-testid="v4-composer"]');
    var timeline = $('[data-testid="v4-timeline"]');
    var empty = $('[data-testid="chat-empty"]');
    var settings = $('[data-testid="settings-page"]');
    var chatRoute = !!(timeline || empty);
    return {
      root: !!root,
      shell: !!shell,
      composer: !!composer,
      settings: !!settings,
      chatRoute: chatRoute,
      ok: !!root && (!chatRoute || !!composer)
    };
  }

  function tag() {
    var root = document.querySelector('#root > div');
    if (root && !root.hasAttribute('data-dsha-zc-root')) {
      root.setAttribute('data-dsha-zc-root', '');
    }
    // 页面真正的应用外壳是内层 flex h-dvh；顶栏留白必须加在它身上，否则
    // 内层 dvh 仍按整个视口计算，会把底部内容顶出屏幕。
    var shell = document.querySelector('#root > div > div > div');
    if (!shell || String(shell.className || '').indexOf('h-dvh') < 0) {
      var shells = document.querySelectorAll('#root .h-dvh');
      shell = shells.length > 1 ? shells[shells.length - 1] : null;
    }
    if (shell && !shell.hasAttribute('data-dsha-zc-shell')) {
      shell.setAttribute('data-dsha-zc-shell', '');
    }
    var sidebar = $('[data-testid="sidebar"]');
    if (sidebar) {
      // aside 外面还有一层负责桌面宽度的 flex-none 容器；抽屉必须移动这一层，
      // 只改内层 aside 会让原宽度继续占住主内容区的横向空间。
      var host = sidebar.parentElement;
      for (var level = 0; level < 4 && host; level += 1, host = host.parentElement) {
        var className = String(host.className || '');
        if (className.indexOf('flex-none') >= 0) {
          host.setAttribute('data-dsha-zc-sidebar-host', '');
          break;
        }
      }
    }
    var column = $('[data-testid="conversation-column"]');
    if (column) {
      var node = column;
      for (var i = 0; i < 6 && node; i += 1, node = node.parentElement) {
        try {
          if (getComputedStyle(node).minWidth === '320px') {
            node.setAttribute('data-dsha-zc-pane', '');
          }
        } catch (error) {
          // 计算样式不可用时跳过这一层，不影响后续节点。
        }
      }
      var pane = column.closest(
        '[data-testid="v4-pane-shell-workspace-main"]'
      );
      if (pane) pane.setAttribute('data-dsha-zc-pane', '');
    }
    // 空会话首屏是居中构图；横屏短屏需要压缩这段装饰区，否则输入框会被推出首屏。
    var empty = $('[data-testid="chat-empty"]');
    if (empty && empty.parentElement && empty.parentElement.parentElement) {
      empty.parentElement.parentElement.setAttribute('data-dsha-zc-empty', '');
    }
  }

  function svg(path, size) {
    return (
      '<svg width="' +
      size +
      '" height="' +
      size +
      '" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
      'stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      path +
      '</svg>'
    );
  }

  function buildChrome() {
    if (document.getElementById('dsha-zc-topbar') || !document.body) return;
    var bar = document.createElement('div');
    bar.id = 'dsha-zc-topbar';
    bar.setAttribute('role', 'navigation');
    bar.innerHTML =
      '<button id="dsha-zc-menu" type="button" aria-label="' +
      labels.menu +
      '" aria-expanded="false">' +
      svg('<path d="M4 7h16M4 12h16M4 17h16"/>', 22) +
      '</button>' +
      '<div id="dsha-zc-title">' +
      '<span id="dsha-zc-brand">ZCode</span>' +
      '<span id="dsha-zc-session"></span>' +
      '</div>' +
      '<button id="dsha-zc-model" type="button" aria-label="' +
      labels.model +
      '">' +
      '<span id="dsha-zc-model-name"></span>' +
      svg('<path d="m6 9 6 6 6-6"/>', 14) +
      '</button>';
    document.body.appendChild(bar);

    var scrim = document.createElement('div');
    scrim.id = 'dsha-zc-scrim';
    scrim.setAttribute('aria-hidden', 'true');
    document.body.appendChild(scrim);

    $('#dsha-zc-menu', bar).addEventListener('click', toggleDrawer);
    scrim.addEventListener('click', closeDrawer);
    $('#dsha-zc-model', bar).addEventListener('click', openModelPicker);
    bar.addEventListener('click', function (event) {
      event.stopPropagation();
    });
  }

  function toggleDrawer() {
    if (document.documentElement.classList.contains('dsha-zc-drawer-open')) {
      closeDrawer();
    } else {
      openDrawer();
    }
  }

  function openDrawer() {
    document.documentElement.classList.add('dsha-zc-drawer-open');
    var button = document.getElementById('dsha-zc-menu');
    if (button) button.setAttribute('aria-expanded', 'true');
    post({ type: 'drawer', open: true });
  }

  function closeDrawer() {
    document.documentElement.classList.remove('dsha-zc-drawer-open');
    var button = document.getElementById('dsha-zc-menu');
    if (button) button.setAttribute('aria-expanded', 'false');
    post({ type: 'drawer', open: false });
  }

  function openModelPicker() {
    var trigger = $('[data-testid="chat-model-select-trigger"]');
    if (trigger) {
      trigger.click();
      return;
    }
    var composer = $('[data-testid="v4-composer"]');
    if (composer) {
      var fallback = composer.querySelector('[data-testid="chat-mode-select-trigger"]');
      if (fallback) fallback.click();
    }
  }

  function pageTitle() {
    var title = $('[data-testid="v4-session-title"]');
    var value = title ? title.getAttribute('data-title') || '' : '';
    if (value.trim()) return value.trim();
    var workspace = $('[data-testid="workspace-title"]');
    value = textOf(workspace);
    if (value) return value;
    value = (document.title || '').replace(/^ZCode\s*[-–—]\s*/, '').trim();
    if (value && value !== 'ZCode' && !/^Web\s*\+/.test(value)) return value;
    return labels.workspace;
  }

  function syncText(node, value) {
    if (!node) return;
    if (node.textContent !== value) node.textContent = value;
  }

  function refresh() {
    if (!document.body) return;
    var isPhone = applyMode();
    tag();

    var state = structure();
    var broken =
      !state.root || (state.shell && state.chatRoute && !state.composer);
    if (broken) {
      document.documentElement.classList.remove('dsha-zc-phone');
      document.documentElement.classList.remove('dsha-zc-chat');
      document.documentElement.classList.remove('dsha-zc-drawer-open');
      if (window.__dshaZcodeAdapterOk !== false) {
        window.__dshaZcodeAdapterOk = false;
        post({ type: 'adapter-mismatch', version: VERSION });
      }
      return;
    }
    window.__dshaZcodeAdapterOk = true;

    var chrome = isPhone && state.shell && !state.settings;
    document.documentElement.classList.toggle('dsha-zc-chat', chrome);
    if (!chrome) closeDrawer();

    if (chrome) {
      syncText(document.getElementById('dsha-zc-session'), pageTitle());
      var trigger = $('[data-testid="chat-model-select-trigger"]');
      var modelButton = document.getElementById('dsha-zc-model');
      var modelName = textOf(trigger);
      if (modelButton) {
        modelButton.style.display = modelName ? 'inline-flex' : 'none';
        syncText(
          document.getElementById('dsha-zc-model-name'),
          modelName || labels.model
        );
      }
    }

    if (window.__dshaZcodeAuthWatch && state.composer) {
      window.__dshaZcodeAuthWatch = false;
      post({ type: 'auth-complete', version: VERSION });
    }

    window.__dshaZcodeState = {
      version: VERSION,
      phone: isPhone,
      chrome: chrome,
      adapterOk: true
    };
  }

  var scheduled = false;
  var lastRun = 0;

  function schedule() {
    if (scheduled) return;
    scheduled = true;
    var run = function () {
      scheduled = false;
      var now = Date.now();
      if (now - lastRun < 350) {
        window.setTimeout(schedule, 350 - (now - lastRun));
        return;
      }
      lastRun = now;
      refresh();
    };
    if (window.requestAnimationFrame) window.requestAnimationFrame(run);
    else window.setTimeout(run, 16);
  }

  function boot() {
    installStyle();
    buildChrome();
    refresh();

    var observer = new MutationObserver(function (records) {
      for (var i = 0; i < records.length; i += 1) {
        var target = records[i].target;
        if (
          target &&
          target.nodeType === 1 &&
          target.closest &&
          target.closest('#dsha-zc-topbar, #dsha-zc-scrim')
        ) {
          return;
        }
      }
      schedule();
    });
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      characterData: true
    });

    document.addEventListener(
      'click',
      function (event) {
        if (!document.documentElement.classList.contains('dsha-zc-drawer-open')) {
          return;
        }
        var node = event.target;
        if (!node || !node.closest) return;
        // 顶栏是抽屉开关本身，不能算"点在外面"。
        if (node.closest('#dsha-zc-topbar')) return;
        var host = document.querySelector('[data-dsha-zc-sidebar-host]');
        if (host && host.contains(node)) return;
        closeDrawer();
      },
      true
    );

    document.addEventListener(
      'click',
      function (event) {
        if (!document.documentElement.classList.contains('dsha-zc-drawer-open')) {
          return;
        }
        var node = event.target;
        if (!node || !node.closest) return;
        if (
          node.closest(
            '[data-testid^="task-item"], [data-testid^="virtual-project"], ' +
              '[data-testid="task-new-button"], [data-testid="task-archive"]'
          )
        ) {
          window.setTimeout(closeDrawer, 0);
        }
      },
      true
    );

    document.addEventListener('click', blobDownload, true);

    if (window.visualViewport) {
      window.visualViewport.addEventListener('resize', syncImeFallback, {
        passive: true
      });
      window.visualViewport.addEventListener('scroll', syncImeFallback, {
        passive: true
      });
    }

    document.addEventListener(
      'keydown',
      function (event) {
        if (event.key === 'Escape') closeDrawer();
      },
      true
    );

    window.addEventListener('resize', schedule, { passive: true });
    window.addEventListener('orientationchange', schedule, { passive: true });

    post({ type: 'adapter', status: 'ok', version: VERSION });
  }

  window.__dshaZcodeRefresh = refresh;
  window.__dshaZcodeCloseDrawer = function () {
    if (document.documentElement.classList.contains('dsha-zc-drawer-open')) {
      closeDrawer();
      return true;
    }
    return false;
  };
  window.__dshaZcodeOpenDrawer = openDrawer;

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot, { once: true });
  } else {
    boot();
  }
})();
