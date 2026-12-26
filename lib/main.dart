import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:app_links/app_links.dart';
import 'package:connectivity_plus/connectivity_plus.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:home_widget/home_widget.dart';
import 'package:http/http.dart' as http;
import 'package:package_info_plus/package_info_plus.dart';
import 'package:path_provider/path_provider.dart';
import 'package:quick_actions/quick_actions.dart';
import 'package:url_launcher/url_launcher.dart';
import 'package:wakelock_plus/wakelock_plus.dart';
import 'package:webview_flutter/webview_flutter.dart';
import 'package:webview_flutter_android/webview_flutter_android.dart';

import 'diagnostics.dart';
import 'ejs_cache.dart';
import 'intro.dart';
import 'log.dart';
import 'offline_games.dart';
import 'rom_import.dart';
import 'settings.dart';
import 'settings_screen.dart';
import 'starter.dart';
import 'wol.dart';

/// Default library location; the live value comes from [AppSettings.siteUrl].
/// Overridable at build time with --dart-define=SITE_URL=...
const String kSiteUrl = String.fromEnvironment(
  'SITE_URL',
  defaultValue: kTailnetUrl,
);

const String kGithubRepo = 'OmniGodgeta/shadowswords';
const MethodChannel _native = MethodChannel('shadowswords/native');

/// Lets background helpers surface a snackbar.
final GlobalKey<ScaffoldMessengerState> messengerKey =
    GlobalKey<ScaffoldMessengerState>();
final GlobalKey<NavigatorState> navigatorKey = GlobalKey<NavigatorState>();

/// True when semver [a] is strictly newer than [b] (compares major.minor.patch).
bool isVersionNewer(String a, String b) {
  final pa = a.split('.').map((s) => int.tryParse(s.trim()) ?? 0).toList();
  final pb = b.split('.').map((s) => int.tryParse(s.trim()) ?? 0).toList();
  for (var i = 0; i < 3; i++) {
    final x = i < pa.length ? pa[i] : 0;
    final y = i < pb.length ? pb[i] : 0;
    if (x != y) return x > y;
  }
  return false;
}

late final AppSettings settings;

void main() {
  runZonedGuarded(() async {
    WidgetsFlutterBinding.ensureInitialized();
    FlutterError.onError = (details) {
      logEvent('flutter error: ${details.exceptionAsString()}');
      FlutterError.presentError(details);
    };
    settings = await AppSettings.load();
    logEvent('app start');
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
    SystemChrome.setPreferredOrientations([DeviceOrientation.portraitUp]);
    runApp(const ShadowSwordsApp());
  }, (error, stack) => logEvent('uncaught: $error'));
}

class ShadowSwordsApp extends StatelessWidget {
  const ShadowSwordsApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'RetroVerse',
      scaffoldMessengerKey: messengerKey,
      navigatorKey: navigatorKey,
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF6D28D9),
          brightness: Brightness.dark,
        ),
        useMaterial3: true,
      ),
      home: const WebShell(),
    );
  }
}

class WebShell extends StatefulWidget {
  const WebShell({super.key});

  @override
  State<WebShell> createState() => _WebShellState();
}

class _WebShellState extends State<WebShell> with WidgetsBindingObserver {
  late final WebViewController _controller;
  late final RomImport _romImport;
  final EjsCache _ejs = EjsCache(upstreamBase: settings.siteUrl);
  final _appLinks = AppLinks();
  StreamSubscription<Uri>? _linkSub;
  StreamSubscription<List<ConnectivityResult>>? _connSub;

  String _siteHost = Uri.parse(kSiteUrl).host;
  int _progress = 0;
  bool _loading = true;
  bool _hasError = false;
  ReachFailure? _reachFailure;
  DateTime? _httpErrorAt;
  bool get _httpErrorJustNow => _httpErrorAt != null && DateTime.now().difference(_httpErrorAt!) < const Duration(seconds: 3);
  bool _playing = false;
  // Streamed consoles (Selkies) load in this WebView on the same host, on
  // their own port. They are not an EJS #/play route, so they must not use
  // the landscape lock — the phone's own rotation has to change the stream.
  bool _streaming = false;
  String? _streamSys;
  static const Set<int> _streamPorts = {8722, 8723, 8724, 8725, 8726, 8727, 8731, 8734, 8735, 8736};
  static const Map<int, String> _streamSysForPort = {
    8722: 'ps2',
    8723: 'gc',
    8724: 'xbox',
    8725: 'wiiu',
    8726: 'dreamcast',
    8727: 'n3ds',
    8731: 'switch',
    8734: 'xbox360',
    8735: 'ps3',
    8736: 'bigscreen',
  };
  DateTime? _lastBackPress;
  String? _updateVersion;
  bool _updateDismissed = false;
  bool _updateBusy = false;
  double? _updateProgress;
  String? _updateError;
  String? _pendingUpdatePath;
  String? _pendingHash; // from a shortcut / deep link, applied once ready
  bool _firstLoadDone = false;
  bool _showSting = true;
  bool _showIntro = false;
  Timer? _healthProbeTimer;
  bool _probeLastHealthy = true;

  // Netplay invite notifications (native poll while backgrounded).
  String? _notifyCid;
  String? _notifyOrigin;
  String? _notifyKey;
  String? _notifyAuth;
  String? _partyId;
  bool _partyWatcher = false;
  bool _notifyOn = true;
  bool _inviteWatchRunning = false;
  bool _backgrounded = false;
  // True while a party call is live; back then backgrounds the app instead of
  // exiting so the call (foreground service) keeps running.
  bool _partyActive = false;
  // An invite tapped while the app was cold-starting; applied after first load.
  String? _pendingInviteUrl;
  bool _launchInviteChecked = false;
  // Only reopen the system installer after the user was sent to grant
  // "install unknown apps". Reopening on every resume stole the screen
  // during a game or a call.
  bool _updateNeedsPermission = false;

  Future<void> _reclaimPartyEngine() async {
    try {
      final raw = await _native.invokeMethod('consumePartyEngine');
      if (raw is! Map) return;
      final id = (raw['id'] as String?)?.trim() ?? '';
      if (id.isEmpty) return;
      final watcher = raw['watcher'] == true;
      _partyActive = true;
      _partyId = id;
      // Drop the hidden page before the foreground page joins, so two
      // pollers never share the seat.
      await _native.invokeMethod('partyEngineRelease');
      await _controller.runJavaScript(
        'window.__sswRejoinParty && window.__sswRejoinParty(${jsonEncode(id)}, ${watcher ? 'true' : 'false'});',
      );
    } catch (_) {}
  }

  // RV-28: the site works offline from its cache, so an "off" PC doesn't
  // always show the error screen. Ask the PC's starter instead and offer Start.
  DateTime? _pcCheckedAt;
  Future<void> _checkPcOff() async {
    if (settings.starterToken.isEmpty || _playing || _streaming) return;
    final now = DateTime.now();
    if (_pcCheckedAt != null && now.difference(_pcCheckedAt!) < const Duration(seconds: 20)) return;
    _pcCheckedAt = now;
    final up = await starterSiteUp(settings);
    if (up != false || !mounted || _hasError) return;   // the error screen has its own Start
    messengerKey.currentState
      ?..clearSnackBars()
      ..showSnackBar(SnackBar(
        content: const Text('RetroVerse is off on the PC'),
        duration: const Duration(minutes: 2),
        action: SnackBarAction(
          label: 'Start',
          onPressed: () async {
            messengerKey.currentState?.showSnackBar(const SnackBar(content: Text('Starting RetroVerse on the PC…'), duration: Duration(minutes: 3)));
            final r = await starterAction(settings, 'start');
            messengerKey.currentState
              ?..clearSnackBars()
              ..showSnackBar(SnackBar(content: Text(r.message)));
            if (r.ok) {
              await Future.delayed(const Duration(seconds: 3));
              await _reload();
            }
          },
        ),
      ));
  }

  void _syncInviteWatch() {
    final want = _backgrounded && (_notifyOn || settings.notifyNights) &&
        (settings.notifyInvites || settings.notifyNights) &&
        (_notifyCid?.isNotEmpty ?? false) && (_notifyOrigin?.isNotEmpty ?? false);
    if (want == _inviteWatchRunning) return;
    _inviteWatchRunning = want;
    if (want) {
      _native.invokeMethod('startInviteWatch', {
        'cid': _notifyCid,
        'origin': _notifyOrigin,
        'notifyKey': _notifyKey,
        'auth': _notifyAuth ?? '',
        'invites': settings.notifyInvites && _notifyOn,
        'nights': settings.notifyNights,
      });
    } else {
      _native.invokeMethod('stopInviteWatch');
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _siteHost = Uri.parse(settings.siteUrl).host;
    _native.setMethodCallHandler(_onNativeCall);
    _initWebView();
    _initShortcuts();
    _initDeepLinks();
    _initConnectivity();
    _initHomeWidget();
    _checkForUpdate();
    _takeLaunchInvite();
    _checkPcOff();
    _romImport = RomImport(
      runJs: (js) async {
        if (!_firstLoadDone) return false;
        await _controller.runJavaScript(js);
        return true;
      },
      onStatus: (m) => messengerKey.currentState
        ?..clearSnackBars()
        ..showSnackBar(SnackBar(content: Text(m))),
    )..start();
    if (settings.keepScreenOnAlways) WakelockPlus.enable();
    if (settings.wolEnabled) _wake();
    if (settings.offlineEmulator) _ejs.start();
  }

  Future<void> _wake() async {
    if (settings.wolMac.trim().isEmpty) return;
    final err = await sendMagicPacket(settings.wolMac,
        broadcast: settings.wolBroadcast);
    logEvent('wake-on-lan: ${err ?? 'sent'}');
  }

  static const _kUserAgent = 'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 '
      '(KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36 '
      'ShadowSwordsApp';

  // RV-46: on a TV (Android TV / Google TV) the site switches to its
  // remote-and-controller layout; it reads " RetroVerseTV" in the user agent.
  Future<void> _firstLoad() async {
    try {
      final tv = await _native.invokeMethod<bool>('isTv') ?? false;
      if (tv) {
        logEvent('tv mode');
        await _controller.setUserAgent('$_kUserAgent RetroVerseTV');
      }
    } catch (_) {}
    await _controller.loadRequest(Uri.parse(settings.siteUrl));
  }

  void _initWebView() {
    _controller = WebViewController()
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(const Color(0xFF0B0B0F))
      ..setUserAgent(_kUserAgent)
      ..addJavaScriptChannel(
        'SSExternal',
        onMessageReceived: (msg) => _openExternal(msg.message),
      )
      ..addJavaScriptChannel(
        'SSTV',
        onMessageReceived: (msg) => _openLiveTv(msg.message),
      )
      ..addJavaScriptChannel(
        'SSRom',
        onMessageReceived: (msg) {
          if (msg.message.startsWith('error:')) {
            messengerKey.currentState
              ?..clearSnackBars()
              ..showSnackBar(
                const SnackBar(content: Text("Couldn't load that ROM")),
              );
          }
        },
      )
      ..addJavaScriptChannel(
        'SSMediaChannel',
        onMessageReceived: (msg) => _onMusicState(msg.message),
      )
      ..addJavaScriptChannel(
        'SSCores',
        onMessageReceived: (msg) {
          try {
            final list = (jsonDecode(msg.message) as List).cast<String>();
            if (list.isNotEmpty) settings.knownCores = list;
          } catch (_) {}
        },
      )
      ..addJavaScriptChannel(
        'SSPlay',
        onMessageReceived: (msg) => _setPlaying(msg.message == '1'),
      )
      ..addJavaScriptChannel(
        // Native emulator player: the site posts a JSON game description.
        'SSNative',
        onMessageReceived: (msg) async {
          logEvent('native play ${msg.message.length} bytes');
          final ok = await _native.invokeMethod<bool>('nativePlay', msg.message) ?? false;
          if (!ok) {
            try {
              await _controller.runJavaScript(
                  'window.dispatchEvent(new CustomEvent("ssw-native-exit",{detail:{result:"failed"}}))');
            } catch (_) {}
          }
        },
      )
      ..addJavaScriptChannel(
        'SSNotify',
        onMessageReceived: (msg) {
          // Site registers the presence id + origin so we can watch for netplay
          // invites natively while backgrounded.
          try {
            final d = jsonDecode(msg.message) as Map;
            _notifyCid = (d['cid'] as String?)?.trim();
            _notifyOrigin = (d['origin'] as String?)?.trim();
            final key = (d['notifyKey'] as String?)?.trim();
            if (key != null && key.isNotEmpty) _notifyKey = key;
            final partyId = (d['partyId'] as String?)?.trim();
            if (partyId != null && partyId.isNotEmpty) _partyId = partyId;
            if (d.containsKey('watcher')) _partyWatcher = d['watcher'] == true;
            // RV-24: sign-in for game-night reminders. RV-28: the owner's
            // token powers Start/Stop RetroVerse when the site is off.
            final auth = (d['auth'] as String?)?.trim();
            _notifyAuth = (auth != null && auth.isNotEmpty) ? auth : null;
            if (d['owner'] == true && _notifyAuth != null) settings.starterToken = _notifyAuth!;
            _notifyOn = d['on'] != false;
            _syncInviteWatch();
            if (d['mic'] == true) _native.invokeMethod('requestMic');
            // Party call lifecycle: keep it alive in the background + bubble.
            // Site mute toggles re-post {party:true, muted:...} — that is a mute
            // update, not a fresh start (partyMute used to be dead code).
            if (d['party'] == true) {
              final muted = d['muted'] == true;
              if (_partyActive) {
                _native.invokeMethod('partyMute', muted);
              } else {
                _partyActive = true;
                _native.invokeMethod('partyStart', {
                  'muted': muted,
                  'origin': _notifyOrigin,
                  'partyId': _partyId,
                  'cid': _notifyCid,
                  'watcher': _partyWatcher,
                  'notifyKey': _notifyKey,
                });
                // Opening overlay settings immediately backgrounds the new
                // call before the mesh is up. Ask a moment later, and only
                // if the call is still going.
                Future.delayed(const Duration(seconds: 3), () {
                  if (!_partyActive) return;
                  _native.invokeMethod<bool>('canOverlay').then((can) {
                    if (can == false && _partyActive) _native.invokeMethod('requestOverlay');
                  }).catchError((_) {});
                });
              }
            } else if (d['party'] == false) {
              if (_partyActive) {
                _partyActive = false;
                _native.invokeMethod('partyStop');
              }
            } else if (d['partyMute'] is bool) {
              _native.invokeMethod('partyMute', d['partyMute']);
            }
          } catch (_) {}
        },
      )
      ..setNavigationDelegate(
        NavigationDelegate(
          onProgress: (p) => setState(() => _progress = p),
          onPageStarted: (_) => setState(() {
            _loading = true;
            // Android loads its own error page right after an HTTP error;
            // don't let that clear the error we just showed.
            if (!_httpErrorJustNow) _hasError = false;
          }),
          onPageFinished: (_) {
            setState(() {
              _loading = false;
              if (!_httpErrorJustNow) _reachFailure = null;
            });
            _patchExternalLinks();
            _injectMediaBridge();
            _announceNative();
            _injectEjsBase();
            if (!_showSting) _tellIntroDone();
            if (settings.offlineEmulator) _fetchCoreList();
            if (settings.hapticControls) _injectHaptics();
            if (!_firstLoadDone) {
              _firstLoadDone = true;
              if (_launchInviteChecked && _pendingInviteUrl == null) {
                _restoreLastGameIfNeeded();
                _applyPendingHash();
              }
            }
            if (_launchInviteChecked) _openPendingInvite();
            _reclaimPartyEngine();
            _romImport.onPageReady();
          },
          onUrlChange: (change) => _onUrlChange(change.url ?? ''),
          onNavigationRequest: (req) {
            final host = Uri.tryParse(req.url)?.host ?? '';
            if (host.isNotEmpty && host != _siteHost) {
              _openExternal(req.url);
              return NavigationDecision.prevent;
            }
            return NavigationDecision.navigate;
          },
          // RV-28: with RetroVerse off, tailscale serve answers the page
          // itself with 502. That isn't a network error, so it used to show
          // Android's raw "Web page not available" page instead of ours.
          onHttpError: (error) {
            final code = error.response?.statusCode ?? 0;
            final req = error.request?.uri;
            final mainPage = req != null && req.host == _siteHost && (req.path == '/' || req.path.isEmpty || req.path == '/player.html');
            if (code >= 500 && mainPage) {
              _httpErrorAt = DateTime.now();
              logEvent('page answered $code');
              setState(() {
                _hasError = true;
                _loading = false;
                _reachFailure = ReachFailure.serverError;
              });
              _checkPcOff();
            }
          },
          onWebResourceError: (error) {
            if (error.isForMainFrame ?? true) {
              logEvent('load failed: ${error.errorCode} ${error.description}');
              setState(() {
                _hasError = true;
                _loading = false;
              });
              _runDiagnosis();
            }
          },
        ),
      );
    _firstLoad();
    // Netplay voice chat calls getUserMedia inside the WebView. Android's
    // WebView refuses it unless the app grants the permission request; grant
    // audio (and camera) capture here. The Android RECORD_AUDIO runtime grant
    // is requested separately (SSNotify "mic" → requestMic).
    try {
      final platform = _controller.platform;
      // Off in releases; `--dart-define=RV_WEBDEBUG=true` for a test build
      // that chrome://inspect (or adb + DevTools protocol) can attach to.
      if (const bool.fromEnvironment('RV_WEBDEBUG')) AndroidWebViewController.enableDebugging(true);
      if (platform is AndroidWebViewController) {
        // Android WebView defaults to requiring a user gesture before any
        // <video> element may play — true even for muted, autoplay-attribute
        // video. The netplay/mirror video (#np-video) usually gets away with
        // it because it starts after several taps already happened getting
        // into a game, but the watch-party page's video is populated
        // asynchronously once a WebRTC track arrives, which isn't a gesture
        // in the WebView's eyes — so it stays on the native "tap to play"
        // placeholder even though our JS already promoted it to visible.
        platform.setMediaPlaybackRequiresUserGesture(false);
        platform.setOnPlatformPermissionRequest((request) async {
          // Some webview_flutter versions expose audio capture as a dedicated
          // type; match either so the OS permission is always requested.
          final needsMic = request.types
                  .contains(WebViewPermissionResourceType.microphone) ||
              request.types.any((t) => t.toString().toLowerCase().contains('audio'));
          if (!needsMic) {
            request.grant();
            return;
          }
          final granted =
              await _native.invokeMethod<bool>('requestMic') ?? false;
          if (granted) {
            request.grant();
          } else {
            request.deny();
            messengerKey.currentState?.showSnackBar(
              const SnackBar(content: Text('Microphone permission is required for voice chat')),
            );
          }
          // Tell the page the OS dialog is settled so it can stop retrying (or
          // explain the denial) instead of reporting a permission error.
          try {
            await _controller.runJavaScript(
              'window.dispatchEvent(new CustomEvent("ssw-mic",{detail:{granted:$granted}}))',
            );
          } catch (_) {}
        });
      }
    } catch (e) {
      logEvent('webview permission handler failed: $e');
    }
  }

  // --- external links -------------------------------------------------------

  // Tell the site which consoles the native player runs.
  Future<void> _announceNative() async {
    try {
      final ids = await _native.invokeMethod<List<dynamic>>('nativeSystems') ?? const [];
      await _controller.runJavaScript('window.__sswNative=${jsonEncode(ids)};'
          'window.dispatchEvent(new Event("ssw-native-ready"));');
    } catch (_) {}
  }

  void _patchExternalLinks() {
    _controller.runJavaScript('''
      (function () {
        if (window.__ssPatched) return;
        window.__ssPatched = true;
        window.open = function (u) {
          try { if (u) SSExternal.postMessage('' + u); } catch (e) {}
          return null;
        };
        document.addEventListener('click', function (e) {
          var a = e.target && e.target.closest
              ? e.target.closest('a[target="_blank"], a[rel~="external"]') : null;
          if (a && a.href) {
            e.preventDefault();
            e.stopPropagation();
            SSExternal.postMessage(a.href);
          }
        }, true);
      })();
    ''');
  }

  Future<void> _openExternal(String url) async {
    final uri = Uri.tryParse(url);
    if (uri == null) return;
    if (await canLaunchUrl(uri)) {
      await launchUrl(uri, mode: LaunchMode.externalApplication);
    }
  }

  Future<void> _openLiveTv(String json) async {
    try {
      final data = jsonDecode(json) as Map;
      final url = data['url'] as String?;
      if (url == null || url.isEmpty) return;
      // Used to prefix the stream URL with "vlc://" (producing e.g.
      // "vlc://https://host/stream.m3u8") hoping Android would route it to
      // VLC specifically. That's not a real URI VLC understands — it saw a
      // malformed/nested reference and errored "Multiple media cannot be
      // played" instead of ever playing the actual stream. The stream's own
      // https:// URL, launched the same way every other external link on
      // this site already is, is what Android's app chooser (VLC included)
      // actually knows how to open.
      await _openExternal(url);
    } catch (e) {
      debugPrint('Live TV launch failed: $e');
    }
  }

  // --- web music player <-> native MediaSession bridge -------------------

  bool _musicActive = false;

  /// Give the site a sink for its push-model music-state updates.
  void _injectMediaBridge() {
    _controller.runJavaScript('''
      (function () {
        if (window.SSMediaBridge) return;
        window.SSMediaBridge = { update: function (s) {
          try { SSMediaChannel.postMessage(typeof s === 'string' ? s : JSON.stringify(s)); }
          catch (e) {}
        }};
        // If SSMusic is already up, push an initial state.
        try {
          if (window.SSMusic) window.SSMediaBridge.update(window.SSMusic.getState());
        } catch (e) {}
      })();
    ''');
  }

  Future<void> _onMusicState(String json) async {
    Map<String, dynamic> st = const {};
    try {
      st = (jsonDecode(json) as Map).cast<String, dynamic>();
    } catch (_) {}
    final active = st['active'] == true;
    try {
      if (active) {
        await _native.invokeMethod('updateMusic', json);
        _musicActive = true;
      } else if (_musicActive) {
        await _native.invokeMethod('stopMusic');
        _musicActive = false;
      }
    } catch (_) {}
    _pushMusicWidget(active, st);
  }

  String _lastWidgetTrack = '';

  Future<void> _pushMusicWidget(bool active, Map<String, dynamic> st) async {
    final title = active ? (st['title'] as String? ?? '') : '';
    final artist = active ? (st['artist'] as String? ?? '') : '';
    final playing = active && st['playing'] == true;
    final sig = '$title|$artist|$playing';
    if (sig == _lastWidgetTrack) return;
    _lastWidgetTrack = sig;
    try {
      await HomeWidget.saveWidgetData<String>('music_title', title);
      await HomeWidget.saveWidgetData<String>('music_artist', artist);
      await HomeWidget.saveWidgetData<bool>('music_playing', playing);
      await HomeWidget.saveWidgetData<bool>('music_active', active);
      await HomeWidget.updateWidget(androidName: 'ShadowSwordsWidgetProvider');
    } catch (_) {}
  }

  Future<dynamic> _onNativeCall(MethodCall call) async {
    if (call.method == 'installStatus') {
      // PackageInstaller reported a failure after commit (InstallStatusReceiver).
      if (mounted) {
        setState(() {
          _updateBusy = false;
          _updateError = '${call.arguments ?? 'install failed'}';
        });
      }
      return null;
    }
    if (call.method == 'nativeExit') {
      // Native player closed: tell the page (it returns to the game page).
      final r = jsonEncode('${call.arguments ?? '{}'}');
      logEvent('native player exit ${call.arguments}');
      try {
        await _controller.runJavaScript(
            'window.dispatchEvent(new CustomEvent("ssw-native-exit",{detail:JSON.parse($r)}))');
      } catch (_) {}
      return null;
    }
    if (call.method == 'openInvite') {
      // Tapped a native invite notification — open its join link in the WebView.
      final url = call.arguments as String? ?? '';
      if (url.isEmpty) return null;
      if (!_firstLoadDone) { _pendingInviteUrl = url; return null; }
      try { await _controller.loadRequest(Uri.parse(url)); } catch (_) {}
      return null;
    }
    if (call.method == 'partyAction') {
      // Notification / floating-bubble controls for the party call.
      final action = call.arguments as String? ?? '';
      await _controller.runJavaScript(
        'window.__sswPartyAction && window.__sswPartyAction(${jsonEncode(action)});',
      );
      return null;
    }
    if (call.method != 'transport') return null;
    final e = call.arguments as String? ?? '';
    final js = switch (e) {
      'play' => 'SSMusic.play()',
      'pause' => 'SSMusic.pause()',
      'next' => 'SSMusic.next()',
      'prev' => 'SSMusic.prev()',
      'stop' => 'SSMusic.stop()',
      _ when e.startsWith('seek:') => 'SSMusic.seek(${int.tryParse(e.substring(5)) ?? 0})',
      _ => null,
    };
    if (js != null) {
      await _controller.runJavaScript('window.SSMusic && $js;');
    }
    return null;
  }

  // --- offline emulator: point the site at the app's local EJS cache -----

  // The opening is over: the page may now start sound (the Home game preview
  // waits for this, so its audio never plays under the opening voice).
  void _tellIntroDone() {
    _controller.runJavaScript(
        'window.__sswIntroDone = true; window.dispatchEvent(new Event("ssw-intro-done"));').catchError((_) {});
  }

  void _injectEjsBase() {
    final base = settings.offlineEmulator ? _ejs.baseUrl : null;
    if (base == null) return;
    _controller.runJavaScript('window.__ssEjsBase = ${jsonEncode(base)};');
  }

  void _fetchCoreList() {
    _controller.runJavaScript(
      'window.sswCores && Promise.resolve(sswCores()).then('
      'function (c) { try { SSCores.postMessage(JSON.stringify(c)); } catch (e) {} });',
    );
  }

  // --- haptics on the emulator's touch controls ----------------------------

  void _injectHaptics() {
    _controller.runJavaScript('''
      (function () {
        if (window.__ssHaptics || !navigator.vibrate) return;
        window.__ssHaptics = true;
        document.addEventListener('touchstart', function (e) {
          var t = e.target;
          if (t && t.closest && t.closest(
              '.ejs_button, .ejs_dpad, [class*="ejs_"] button, .ejs_context_menu_button')) {
            navigator.vibrate(8);
          }
        }, { passive: true, capture: true });
      })();
    ''');
  }

  // --- game-running detection: wake lock + rotation -----------------------

  static final RegExp _playingRe = RegExp(r'#/play/[^/]+/.+');

  bool _isStreamUrl(String url) {
    final uri = Uri.tryParse(url);
    if (uri == null) return false;
    return _streamPorts.contains(uri.port);
  }

  // Selkies' websocket can stay open after the phone leaves, so the server's
  // viewer count never hits zero and the emulator keeps the GPU. Tell the
  // server directly. Wii shares the GameCube container, and port 8723 maps
  // to that container either way.
  Future<void> _stopHostStream(String sys) async {
    try {
      final uri = Uri.parse(settings.siteUrl).replace(path: '/stream/stop');
      await http
          .post(uri, headers: {'content-type': 'application/json'}, body: jsonEncode({'sys': sys}))
          .timeout(const Duration(seconds: 4));
    } catch (e) {
      logEvent('stream stop failed: $e');
    }
  }

  void _onUrlChange(String url) {
    final playing = _playingRe.hasMatch(url);
    final streaming = _isStreamUrl(url);
    final nextSys = streaming ? _streamSysForPort[Uri.tryParse(url)?.port ?? 0] : null;
    if (_streamSys != null && nextSys == null) {
      final leaving = _streamSys!;
      _streamSys = null;
      _stopHostStream(leaving);
    } else {
      _streamSys = nextSys;
    }
    if (playing) {
      final hash = Uri.tryParse(url)?.fragment;
      if (hash != null && hash.isNotEmpty) settings.rememberGame('#$hash');
    } else if (!streaming) {
      settings.forgetGame();
    }
    _setPlaying(playing);
    _setStreaming(streaming);
    // A party stream plays in a frame over #/stream/<sys>, so the URL alone
    // marks it; the same goes for the console page around it.
    final inGame = playing || streaming || (Uri.tryParse(url)?.fragment.startsWith('/stream/') ?? false);
    if (inGame != _padKeysForGame) {
      _padKeysForGame = inGame;
      _native.invokeMethod('setPadKeysForGame', inGame).catchError((_) => null);
    }
  }
  bool _padKeysForGame = false;

  void _setPlaying(bool playing) {
    if (playing == _playing) return;
    setState(() => _playing = playing);
    if (playing) {
      WakelockPlus.enable();
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      if (settings.autoLandscapeForGames) {
        SystemChrome.setPreferredOrientations(const [
          DeviceOrientation.landscapeLeft,
          DeviceOrientation.landscapeRight,
        ]);
      }
    } else if (!_streaming) {
      if (!settings.keepScreenOnAlways) WakelockPlus.disable();
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      SystemChrome.setPreferredOrientations(const [
        DeviceOrientation.portraitUp,
      ]);
    }
  }

  // Follow the sensor. The app otherwise stays locked to portrait, so turning
  // the phone while a streamed console is open does nothing. EJS games still
  // go through _setPlaying and lock to landscape.
  void _setStreaming(bool streaming) {
    if (streaming == _streaming) return;
    setState(() => _streaming = streaming);
    if (streaming) {
      WakelockPlus.enable();
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      SystemChrome.setPreferredOrientations(const [
        DeviceOrientation.portraitUp,
        DeviceOrientation.portraitDown,
        DeviceOrientation.landscapeLeft,
        DeviceOrientation.landscapeRight,
      ]);
    } else if (!_playing) {
      if (!settings.keepScreenOnAlways) WakelockPlus.disable();
      SystemChrome.setPreferredOrientations(const [
        DeviceOrientation.portraitUp,
      ]);
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _checkPcOff();
      _backgrounded = false;
      _syncInviteWatch();
      if (_playing) {
        _controller.runJavaScript('window.__sswResumeNetplay?.()').then(
          (_) {},
          onError: (Object e, StackTrace s) => logEvent("netplay resume signal failed: $e"),
        );
      }
      if (_updateNeedsPermission && _pendingUpdatePath != null && !_updateBusy) {
        _resumePendingUpdate();
      }
      if (!_playing && !_updateBusy) {
        // Re-check after returning from Settings or the package installer so
        // an intermediate release cannot leave a stale update banner.
        _checkForUpdate();
      }
      if (_playing || _streaming || settings.keepScreenOnAlways) WakelockPlus.enable();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden ||
        state == AppLifecycleState.detached) {
      _backgrounded = true;
      _syncInviteWatch();
      final sys = _streamSys;
      if (sys != null) _stopHostStream(sys);
      if (_playing) {
        _controller.runJavaScript('window.__sswBackgroundNetplay?.()').then(
          (_) {},
          onError: (Object e, StackTrace s) => logEvent("netplay background save signal failed: $e"),
        );
      }
      if (!settings.keepScreenOnAlways) WakelockPlus.disable();
    }
  }

  // --- shortcuts / deep links / widget -----------------------------------

  void _initShortcuts() {
    const actions = QuickActions();
    actions.initialize((type) {
      const map = {
        'play': '#/play',
        'random': '#/play/random',
        'movies': '#/movies',
        'netplay': '#/netplay',
      };
      if (type == 'settings') {
        _openSettings();
        return;
      }
      final hash = map[type];
      if (hash != null) _goHashOrPend(hash);
    });
    actions.setShortcutItems(const [
      ShortcutItem(type: 'play', localizedTitle: 'Play'),
      ShortcutItem(type: 'random', localizedTitle: 'Surprise me'),
      ShortcutItem(type: 'netplay', localizedTitle: 'Netplay'),
      ShortcutItem(type: 'movies', localizedTitle: 'Movies'),
      ShortcutItem(type: 'settings', localizedTitle: 'Settings'),
    ]);
  }

  Future<void> _initDeepLinks() async {
    try {
      final initial = await _appLinks.getInitialLink();
      if (initial != null) _handleLink(initial);
    } catch (_) {}
    _linkSub = _appLinks.uriLinkStream.listen(_handleLink, onError: (_) {});
  }

  void _handleLink(Uri uri) {
    String? hash;
    if (uri.scheme == 'shadowswords') {
      // shadowswords://play/nes/game.nes  ->  #/play/nes/game.nes
      final path = [uri.host, uri.path].join('').replaceAll(RegExp(r'^/+'), '');
      if (path.isNotEmpty) hash = path == 'home' ? '#/' : '#/$path';
    } else if (uri.fragment.startsWith('/')) {
      hash = '#${uri.fragment}';
    }
    if (hash == null) return;
    // A room invite (shadowswords://play/snes/game.sfc?join=ROOM, or an
    // https invite link opened with the app) must keep its ?join / ?party
    // query, or the site opens the game without joining. Load it like a
    // notification invite.
    final join = uri.queryParameters['join'] ?? '';
    final party = uri.queryParameters['party'] ?? '';
    final hex = RegExp(r'^[0-9a-fA-F]{4,32}$');
    if (hex.hasMatch(join) && hash.startsWith('#/play/')) {
      final q = 'join=$join${hex.hasMatch(party) ? '&party=$party' : ''}';
      final url = '${Uri.parse(settings.siteUrl).replace(query: q, fragment: '')}'
              .replaceAll(RegExp(r'#$'), '') +
          hash;
      logEvent('deep link invite $hash');
      if (!_firstLoadDone || !_launchInviteChecked) {
        _pendingInviteUrl = url;
        _pendingHash = null;
      } else {
        try { _controller.loadRequest(Uri.parse(url)); } catch (_) {}
      }
      return;
    }
    _goHashOrPend(hash);
  }

  Future<void> _initHomeWidget() async {
    HomeWidget.widgetClicked.listen((uri) {
      if (uri != null) _handleLink(uri);
    });
    final launch = await HomeWidget.initiallyLaunchedFromHomeWidget();
    if (launch != null) _handleLink(launch);
  }

  void _goHashOrPend(String hash) {
    if (_firstLoadDone) {
      _navigateHash(hash);
    } else {
      _pendingHash = hash;
    }
  }

  Future<void> _takeLaunchInvite() async {
    try {
      final url = await _native.invokeMethod<String>('consumeJoinUrl');
      if (url != null && url.isNotEmpty) _pendingInviteUrl = url;
    } catch (_) {}
    _launchInviteChecked = true;
    if (_pendingInviteUrl != null) _pendingHash = null;
    if (!_firstLoadDone || !mounted) return;
    if (_pendingInviteUrl == null) _restoreLastGameIfNeeded();
    _applyPendingHash();
    _openPendingInvite();
  }

  void _restoreLastGameIfNeeded() {
    if (_pendingHash != null || _pendingInviteUrl != null) return;
    final age = DateTime.now().millisecondsSinceEpoch - settings.lastGameAt;
    if (settings.lastGameHash.startsWith('#/play/') &&
        age > 0 &&
        age < 15 * 60 * 1000) {
      _pendingHash = settings.lastGameHash;
    }
  }

  void _openPendingInvite() {
    final u = _pendingInviteUrl;
    if (u == null) return;
    _pendingInviteUrl = null;
    try { _controller.loadRequest(Uri.parse(u)); } catch (_) {}
  }

  void _applyPendingHash() {
    final h = _pendingHash;
    if (h != null) {
      _pendingHash = null;
      _navigateHash(h);
    }
  }

  void _navigateHash(String hash) {
    logEvent('navigate $hash');
    _controller.runJavaScript("location.hash = ${jsonEncode(hash)};");
  }

  // --- connectivity: auto-retry when the network returns ------------------

  void _initConnectivity() {
    _connSub = Connectivity().onConnectivityChanged.listen((results) {
      final online = results.any((r) => r != ConnectivityResult.none);
      logEvent('connectivity: ${online ? 'online' : 'offline'}');
      if (online && _hasError) {
        if (settings.wolEnabled) _wake();
        _reload();
      }
    });
    _startHealthProbe();
  }

  void _startHealthProbe() {
    _healthProbeTimer?.cancel();
    _healthProbeTimer =
        Timer.periodic(const Duration(seconds: 30), (_) => _probeHealth());
    // Run probe once immediately
    _probeHealth();
  }

  Future<void> _probeHealth() async {
    final start = DateTime.now();
    try {
      final uri = Uri.parse(settings.siteUrl).replace(path: '/health');
      final resp = await http
          .get(uri)
          .timeout(const Duration(seconds: 8));
      final elapsed = DateTime.now().difference(start).inMilliseconds;
      final healthy = resp.statusCode == 200;
      if (!healthy) _startupUnreachable();
      if (healthy != _probeLastHealthy) {
        logEvent('health probe: ${healthy ? 'recovered' : 'failed'} (${elapsed}ms)');
        if (healthy && _hasError) {
          _reload();
        }
        _probeLastHealthy = healthy;
      }
    } catch (e) {
      final elapsed = DateTime.now().difference(start).inMilliseconds;
      _startupUnreachable();
      if (_probeLastHealthy) {
        logEvent('health probe: failed ($e, ${elapsed}ms)');
        _probeLastHealthy = false;
      }
    }
  }

  // With no network the site's service worker can leave the first load
  // hanging on a blank page with no error event, so the "can't reach" screen
  // (and its "Games on this phone") never appeared. If the PC doesn't answer
  // before the first page has finished, show that screen ourselves.
  void _startupUnreachable() {
    if (_firstLoadDone || _hasError || !mounted) return;
    logEvent('first load: PC not answering, showing the offline screen');
    setState(() {
      _hasError = true;
      _loading = false;
    });
    _runDiagnosis();
  }

  Future<void> _runDiagnosis() async {
    final f = await diagnoseReach(settings.siteUrl);
    logEvent('diagnosis: ${f.name}');
    if (mounted) setState(() => _reachFailure = f);
  }

  // --- update check -----------------------------------------------------

  Future<String?> _fetchLatestNewer() async {
    try {
      final resp = await http.get(
        Uri.parse('https://api.github.com/repos/$kGithubRepo/releases/latest'),
        headers: {'Accept': 'application/vnd.github+json'},
      ).timeout(const Duration(seconds: 8));
      if (resp.statusCode != 200) return null;
      final tag = (jsonDecode(resp.body)['tag_name'] as String?)
          ?.replaceFirst(RegExp('^v'), '');
      if (tag == null) return null;
      final current = (await PackageInfo.fromPlatform()).version;
      return isVersionNewer(tag, current) ? tag : null;
    } catch (_) {
      return null;
    }
  }

  Future<void> _checkForUpdate() async {
    final newer = await _fetchLatestNewer();
    if (newer != null && mounted) setState(() => _updateVersion = newer);
  }

  Future<void> _installUpdate() async {
    if (_updateBusy) return;
    setState(() {
      _updateBusy = true;
      _updateError = null;
      _updateProgress = 0;
      _updateDismissed = false;
    });
    HttpClient? client;
    try {
      final meta = await http.get(
        Uri.parse('https://api.github.com/repos/$kGithubRepo/releases/latest'),
        headers: {
          'Accept': 'application/vnd.github+json',
          'User-Agent': 'RetroVerse-app',
        },
      ).timeout(const Duration(seconds: 12));
      if (meta.statusCode != 200) throw 'release lookup failed';
      final body = jsonDecode(meta.body) as Map<String, dynamic>;
      final assets = (body['assets'] as List?) ?? const [];
      Map<String, dynamic>? apk;
      for (final a in assets) {
        final m = (a as Map).cast<String, dynamic>();
        if ('${m['name']}'.toLowerCase().endsWith('.apk')) { apk = m; break; }
      }
      final url = apk?['browser_download_url'] as String?;
      if (url == null || url.isEmpty) throw 'no APK on the latest release';

      client = HttpClient();
      final req = await client.getUrl(Uri.parse(url));
      req.headers.set('User-Agent', 'RetroVerse-app');
      req.followRedirects = true;
      final res = await req.close();
      if (res.statusCode >= 400) throw 'download failed (${res.statusCode})';
      final total = res.contentLength;
      final dir = await getTemporaryDirectory();
      final file = File('${dir.path}/RetroVerse-update.apk');
      final sink = file.openWrite();
      var got = 0;
      await for (final chunk in res) {
        sink.add(chunk);
        got += chunk.length;
        if (mounted && total > 0) {
          setState(() => _updateProgress = got / total);
        }
      }
      await sink.close();
      _pendingUpdatePath = file.path;

      // Trigger the native installer. "ok" = PackageInstaller session committed;
      // "fallback_ok" = FileProvider ACTION_VIEW launched (still a real install path).
      final status = await _native.invokeMethod<String>('installApk', file.path);

      if (status == 'needPermission') {
        _updateNeedsPermission = true;
        if (mounted) {
          setState(() {
            _updateBusy = false;
            _updateError = 'Allow RetroVerse to install updates, then tap Install again';
          });
        }
        return;
      }

      if (status != 'ok' && status != 'fallback_ok') {
        throw (status ?? 'install failed');
      }
      _updateNeedsPermission = false;

      // Keep _pendingUpdatePath so resume-after-permission / retry still has the APK.
      // PackageInfo.version cannot observe a successful install: on success the
      // process is replaced, and while the confirmation UI is open the old
      // version is still current. Clearing the path here made cancels unrecoverable.
      if (mounted) {
        setState(() {
          _updateProgress = 1.0;
          _updateBusy = false;
          _updateError =
              'Installer opened — tap Update. If nothing happens, tap Install again.';
        });
      }
    } catch (e) {
      logEvent('update install failed: $e');
      if (mounted) {
        setState(() {
          _updateBusy = false;
          _updateError = "Update failed: $e";
        });
      }
    } finally {
      client?.close(force: true);
    }
  }

  Future<void> _resumePendingUpdate() async {
    final path = _pendingUpdatePath;
    if (path == null) return;
    try {
      final status = await _native.invokeMethod<String>("installApk", path);
      // Keep the APK until the process is replaced by a successful install.
      if (status == "ok" || status == "fallback_ok") {
        _updateNeedsPermission = false;
        return;
      }
      if (status == "needPermission") return;
      throw status ?? "install failed";
    } catch (e) {
      logEvent("update resume failed: $e");
      if (mounted) setState(() => _updateError = "Could not open installer; check Android install permission");
    }
  }

  // --- settings / actions ---------------------------------------------

  Future<void> _openSettings() async {
    final urlBefore = settings.siteUrl;
    final reload = await navigatorKey.currentState?.push<bool>(
      MaterialPageRoute(
        builder: (_) => SettingsScreen(
          settings: settings,
          ejs: _ejs,
          onCheckUpdate: _fetchLatestNewer,
          onInstallUpdate: _installUpdate,
          onClearCache: () async {
            await _controller.clearCache();
            await WebViewCookieManager().clearCookies();
          },
        ),
        fullscreenDialog: true,
      ),
    );
    if (!mounted) return;
    setState(() => _siteHost = Uri.parse(settings.siteUrl).host);
    _ejs.upstreamBase = settings.siteUrl;
    if (settings.offlineEmulator) {
      await _ejs.start();
    }
    if (settings.keepScreenOnAlways) {
      WakelockPlus.enable();
    } else if (!_playing) {
      WakelockPlus.disable();
    }
    if (reload == true || settings.siteUrl != urlBefore) _reload();
  }

  Future<void> _screenshot() async {
    try {
      final path = await _native.invokeMethod<String>('screenshot');
      messengerKey.currentState
        ?..clearSnackBars()
        ..showSnackBar(SnackBar(
          content: Text(path != null ? 'Saved to Pictures/RetroVerse' : 'Screenshot failed'),
        ));
    } catch (_) {
      messengerKey.currentState?.showSnackBar(
        const SnackBar(content: Text('Screenshot failed')),
      );
    }
  }

  Future<void> _reload() async {
    setState(() {
      _hasError = false;
      _loading = true;
    });
    await _controller.loadRequest(Uri.parse(settings.siteUrl));
  }

  @override
  void dispose() {
    final sys = _streamSys;
    if (sys != null) _stopHostStream(sys);
    WidgetsBinding.instance.removeObserver(this);
    _healthProbeTimer?.cancel();
    _linkSub?.cancel();
    _connSub?.cancel();
    WakelockPlus.disable();
    _romImport.dispose();
    _ejs.dispose();
    if (_musicActive) _native.invokeMethod('stopMusic').catchError((_) {});
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) async {
        if (didPop) return;
        final messenger = ScaffoldMessenger.of(context);
        if (_streaming) {
          // Leaving the Selkies page drops its websocket. The server then
          // quits the emulator; this just gets us back to the library.
          if (await _controller.canGoBack()) {
            await _controller.goBack();
          } else {
            await _controller.loadRequest(Uri.parse(settings.siteUrl));
          }
          return;
        }
        if (_playing) {
          await _controller.runJavaScript(
            "(function(){try{if(window.exitPlayer)window.exitPlayer();"
            "else{window.__emuUp=false;location.replace(location.pathname+'?_='+Date.now()+'#/play');}}"
            "catch(e){location.replace(location.pathname+'?_='+Date.now()+'#/play');}})();",
          );
          return;
        }
        if (await _controller.canGoBack()) {
          await _controller.goBack();
          return;
        }
        if (_partyActive) {
          // Keep the call alive: move to the background instead of exiting.
          await _native.invokeMethod('backgroundApp');
          return;
        }
        final now = DateTime.now();
        if (_lastBackPress != null &&
            now.difference(_lastBackPress!) < const Duration(seconds: 2)) {
          await SystemNavigator.pop();
          return;
        }
        _lastBackPress = now;
        messenger.clearSnackBars();
        messenger.showSnackBar(
          const SnackBar(
            content: Text('Press back again to exit'),
            duration: Duration(seconds: 2),
          ),
        );
      },
      child: Scaffold(
        backgroundColor: const Color(0xFF0C0B09),
        body: Stack(
          children: [
            SafeArea(
          top: !_playing && !_streaming,
          bottom: !_playing && !_streaming,
          child: Column(
            children: [
              if (_updateVersion != null && !_updateDismissed && !_playing && !_streaming)
                _UpdateBanner(
                  version: _updateVersion!,
                  busy: _updateBusy,
                  progress: _updateProgress,
                  error: _updateError,
                  onInstall: _installUpdate,
                  onDismiss: () => setState(() => _updateDismissed = true),
                ),
              Expanded(
                child: _showIntro
                    ? _IntroCard(onDone: () {
                        settings.seenIntro = true;
                        setState(() => _showIntro = false);
                      })
                    : _hasError
                        ? _ErrorView(
                            failure: _reachFailure,
                            onRetry: () async {
                              if (settings.wolEnabled) await _wake();
                              await _reload();
                            },
                            onSettings: _openSettings,
                            onOpenTailscale: () =>
                                _openExternal('com.tailscale.ipn://'),
                            starter: StartRetroVerseButton(settings: settings, onStarted: () async {
                              messengerKey.currentState?.clearSnackBars();
                              await _reload();
                            }),
                          )
                        : Listener(
                            onPointerDown: _onPointerDown,
                            onPointerUp: _onPointerUp,
                            behavior: HitTestBehavior.translucent,
                            child: Stack(
                              children: [
                                WebViewWidget(controller: _controller),
                                if (_loading)
                                  LinearProgressIndicator(
                                    value:
                                        _progress == 0 ? null : _progress / 100,
                                    minHeight: 2,
                                    backgroundColor: Colors.transparent,
                                  ),
                              ],
                            ),
                          ),
              ),
            ],
          ),
        ),
            if (_showSting)
              Positioned.fill(
                child: BootSting(settings: settings, onDone: () {
                  if (!_showSting) return;
                  setState(() {
                    _showSting = false;
                    _showIntro = !settings.seenIntro;
                  });
                  _tellIntroDone();
                }),
              ),
          ],
        ),
      ),
    );
  }

  // --- power-user gestures ------------------------------------------------
  // Two-finger long-press -> Settings. Three-finger tap -> screenshot.
  final Set<int> _pointers = {};
  Timer? _twoFingerTimer;
  DateTime? _threeFingerAt;

  void _onPointerDown(PointerDownEvent e) {
    _pointers.add(e.pointer);
    if (_pointers.length == 2) {
      _twoFingerTimer?.cancel();
      _twoFingerTimer = Timer(const Duration(milliseconds: 650), () {
        if (_pointers.length == 2) {
          HapticFeedback.mediumImpact();
          _openSettings();
        }
      });
    }
    if (_pointers.length == 3) {
      _threeFingerAt = DateTime.now();
      _twoFingerTimer?.cancel();
    }
  }

  void _onPointerUp(PointerUpEvent e) {
    _pointers.remove(e.pointer);
    _twoFingerTimer?.cancel();
    if (_threeFingerAt != null &&
        DateTime.now().difference(_threeFingerAt!) <
            const Duration(milliseconds: 500) &&
        _pointers.isEmpty) {
      _threeFingerAt = null;
      HapticFeedback.selectionClick();
      _screenshot();
    }
  }
}

class _UpdateBanner extends StatelessWidget {
  const _UpdateBanner({
    required this.version,
    required this.busy,
    required this.progress,
    required this.error,
    required this.onInstall,
    required this.onDismiss,
  });

  final String version;
  final bool busy;
  final double? progress;
  final String? error;
  final VoidCallback onInstall;
  final VoidCallback onDismiss;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final pct = ((progress ?? 0) * 100).clamp(0, 100).round();
    final label = error ??
        (busy
            ? (progress == 1 ? 'Opening installer…' : 'Downloading $pct%')
            : 'RetroVerse $version is available');
    return Material(
      color: scheme.surfaceContainerHighest,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 8, 6, 8),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Row(
              children: [
                const Icon(Icons.system_update_rounded, size: 18),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(label, style: Theme.of(context).textTheme.bodySmall),
                ),
                if (!busy)
                  TextButton(
                    onPressed: onInstall,
                    child: const Text('Install'),
                  ),
                IconButton(
                  icon: const Icon(Icons.close_rounded, size: 18),
                  visualDensity: VisualDensity.compact,
                  onPressed: busy ? null : onDismiss,
                ),
              ],
            ),
            if (busy && progress != null)
              Padding(
                padding: const EdgeInsets.only(top: 6, right: 8),
                child: LinearProgressIndicator(value: progress == 0 ? null : progress),
              ),
          ],
        ),
      ),
    );
  }
}

class _ErrorView extends StatelessWidget {
  const _ErrorView({
    required this.failure,
    required this.onRetry,
    required this.onSettings,
    required this.onOpenTailscale,
    this.starter,
  });

  final ReachFailure? failure;
  final Future<void> Function() onRetry;
  final VoidCallback onSettings;
  final VoidCallback onOpenTailscale;
  final Widget? starter;

  @override
  Widget build(BuildContext context) {
    final title = failure?.title ?? "Couldn't reach RetroVerse";
    final detail = failure?.detail ??
        'Connect Tailscale and make sure the home server is on. '
            "It'll retry on its own when you're back online.";
    final showTailscale =
        failure == null || failure == ReachFailure.serverUnreachable;
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              failure == ReachFailure.serverUnreachable
                  ? Icons.dns_rounded
                  : Icons.wifi_off_rounded,
              size: 56,
            ),
            const SizedBox(height: 16),
            Text(
              title,
              style: Theme.of(context).textTheme.titleMedium,
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 8),
            Text(
              detail,
              style: Theme.of(context).textTheme.bodyMedium,
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 20),
            // RV-28: RetroVerse is off at boot; the owner can start it here.
            if (starter != null && failure != ReachFailure.offline && failure != ReachFailure.noInternet) ...[
              starter!,
              const SizedBox(height: 12),
            ],
            Wrap(
              spacing: 8,
              runSpacing: 8,
              alignment: WrapAlignment.center,
              children: [
                FilledButton.icon(
                  onPressed: onRetry,
                  icon: const Icon(Icons.refresh_rounded),
                  label: const Text('Retry'),
                ),
                // RV-43: kept games play with no PC at all.
                FilledButton.tonalIcon(
                  onPressed: () => Navigator.of(context).push(
                      MaterialPageRoute(builder: (_) => const OfflineGamesScreen())),
                  icon: const Icon(Icons.download_for_offline_rounded),
                  label: const Text('Games on this phone'),
                ),
                if (showTailscale)
                  OutlinedButton.icon(
                    onPressed: onOpenTailscale,
                    icon: const Icon(Icons.vpn_key_rounded),
                    label: const Text('Tailscale'),
                  ),
                OutlinedButton.icon(
                  onPressed: onSettings,
                  icon: const Icon(Icons.settings_rounded),
                  label: const Text('Settings'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _IntroCard extends StatelessWidget {
  const _IntroCard({required this.onDone});

  final VoidCallback onDone;

  Widget _row(BuildContext c, IconData icon, String text) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 8),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Icon(icon, size: 20, color: Theme.of(c).colorScheme.primary),
            const SizedBox(width: 12),
            Expanded(child: Text(text, style: Theme.of(c).textTheme.bodyMedium)),
          ],
        ),
      );

  @override
  Widget build(BuildContext context) {
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.sports_esports_rounded, size: 48),
            const SizedBox(height: 14),
            Text('Welcome to RetroVerse',
                style: Theme.of(context).textTheme.titleLarge),
            const SizedBox(height: 6),
            Text(
              'Your self-hosted game & movie library, in one app.',
              style: Theme.of(context).textTheme.bodyMedium,
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 16),
            _row(context, Icons.vpn_key_rounded,
                'Connect Tailscale on this phone — the library lives on your home server.'),
            _row(context, Icons.power_settings_new_rounded,
                'Keep the home PC awake, or set up Wake-on-LAN in Settings so the app wakes it for you.'),
            _row(context, Icons.touch_app_rounded,
                'Two-finger long-press opens Settings anywhere. Three-finger tap takes a screenshot.'),
            _row(context, Icons.person_rounded,
                'Sign in (menu → Profile) to sync saves and favourites across devices.'),
            const SizedBox(height: 20),
            FilledButton(
              onPressed: onDone,
              child: const Text('Get started'),
            ),
          ],
        ),
      ),
    );
  }
}
