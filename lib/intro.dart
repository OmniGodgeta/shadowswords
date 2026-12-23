import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:video_player/video_player.dart';

import 'log.dart';
import 'settings.dart';

const MethodChannel _native = MethodChannel('shadowswords/native');

/// Opening styles: asset video (rendered by tool/intro/) and its label.
const introStyles = <String, ({String asset, String label})>{
  'ember': (asset: 'assets/intro/retroverse-intro.mp4', label: 'Ember'),
  'pixel': (asset: 'assets/intro/retroverse-intro-pixel.mp4', label: 'Pixel'),
};

/// The phone's ringer is on normal (not silent or vibrate). Unknown -> false,
/// so a failure never makes the intro louder than intended.
Future<bool> _ringerNormal() async {
  try {
    return await _native.invokeMethod<bool>('ringerNormal') ?? false;
  } catch (_) {
    return false;
  }
}

class BootSting extends StatefulWidget {
  const BootSting({super.key, required this.settings, required this.onDone, this.style});

  final AppSettings settings;
  final VoidCallback onDone;

  /// Overrides the saved style (Settings preview).
  final String? style;

  @override
  State<BootSting> createState() => _BootStingState();
}

// Opening sting: a 3.5 s animated RetroVerse logo video with a short original
// sound (assets/intro/*.mp4, rendered by tool/intro/). It plays over the
// WebView while the site loads; tap skips it. Sound plays only when the
// setting is on and the ringer is normal; it uses the media volume. If the
// video can't start within 2 s (codec or asset trouble) the old text fade
// plays instead, so a launch is never stuck behind a black screen.
class _BootStingState extends State<BootSting> with SingleTickerProviderStateMixin {
  late final AnimationController _clock;
  late final CurvedAnimation _title;
  late final CurvedAnimation _line;
  VideoPlayerController? _video;
  var _videoReady = false;
  var _fallback = false;
  var _fading = false;
  Timer? _bye;
  Timer? _giveUp;
  var _closed = false;

  @override
  void initState() {
    super.initState();
    _clock = AnimationController(vsync: this, duration: const Duration(milliseconds: 2600));
    _title = CurvedAnimation(parent: _clock, curve: const Interval(0.08, 0.45, curve: Curves.easeOut));
    _line = CurvedAnimation(parent: _clock, curve: const Interval(0.38, 0.72, curve: Curves.easeOut));
    _giveUp = Timer(const Duration(milliseconds: 2000), _useFallback);
    _startVideo();
  }

  Future<void> _startVideo() async {
    final style = introStyles[widget.style ?? widget.settings.introStyle] ?? introStyles['ember']!;
    final v = VideoPlayerController.asset(style.asset,
        videoPlayerOptions: VideoPlayerOptions(mixWithOthers: true));
    _video = v;
    try {
      final sound = widget.settings.introSound ? _ringerNormal() : Future.value(false);
      await v.initialize();
      if (!mounted || _fallback || _closed) return;
      _giveUp?.cancel();
      await v.setVolume(await sound ? 1 : 0);
      v.addListener(_onVideoTick);
      await v.play();
      setState(() => _videoReady = true);
      // Safety net if the end-of-video event never arrives.
      _bye = Timer(v.value.duration + const Duration(milliseconds: 800), _finish);
    } catch (e) {
      logEvent('intro video failed: $e');
      _useFallback();
    }
  }

  void _onVideoTick() {
    final v = _video;
    if (v == null || !v.value.isInitialized) return;
    if (v.value.hasError) { _useFallback(); return; }
    if (v.value.position >= v.value.duration - const Duration(milliseconds: 60) && !v.value.isPlaying) _finish();
  }

  void _useFallback() {
    if (_fallback || _videoReady || _closed || !mounted) return;
    setState(() => _fallback = true);
    _clock.forward();
    _bye?.cancel();
    _bye = Timer(const Duration(milliseconds: 3000), _finish);
  }

  void _finish() {
    if (_closed) return;
    _closed = true;
    _video?.pause();
    if (!mounted) { widget.onDone(); return; }
    setState(() => _fading = true);
    Timer(const Duration(milliseconds: 260), widget.onDone);
  }

  @override
  void dispose() {
    _bye?.cancel();
    _giveUp?.cancel();
    _video?.removeListener(_onVideoTick);
    _video?.dispose();
    _title.dispose();
    _line.dispose();
    _clock.dispose();
    super.dispose();
  }

  Widget _textSting() => Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          FadeTransition(
            opacity: _title,
            child: const Text(
              'RetroVerse',
              style: TextStyle(fontSize: 44, fontWeight: FontWeight.w700, letterSpacing: -1, color: Color(0xFFF6F1E7)),
            ),
          ),
          const SizedBox(height: 16),
          FadeTransition(
            opacity: _line,
            child: const Text('Grab a beer and play.', style: TextStyle(fontSize: 18, color: Color(0xFFE4B15A))),
          ),
        ],
      );

  @override
  Widget build(BuildContext context) {
    final v = _video;
    return GestureDetector(
      onTap: _finish,
      behavior: HitTestBehavior.opaque,
      child: AnimatedOpacity(
        opacity: _fading ? 0 : 1,
        duration: const Duration(milliseconds: 250),
        child: ColoredBox(
          color: const Color(0xFF0C0B09),
          child: Center(
            child: _videoReady && v != null
                ? FittedBox(
                    // Portrait video: fills a portrait phone, letterboxed in
                    // the same background colour in landscape.
                    fit: BoxFit.contain,
                    child: SizedBox(width: v.value.size.width, height: v.value.size.height, child: VideoPlayer(v)),
                  )
                : _fallback
                    ? _textSting()
                    : const SizedBox.shrink(),
          ),
        ),
      ),
    );
  }
}

/// Full-screen preview of one style from Settings (closes itself).
Future<void> previewIntro(BuildContext context, AppSettings settings, String style) =>
    Navigator.of(context).push(PageRouteBuilder<void>(
      opaque: true,
      pageBuilder: (c, _, _) => BootSting(
        settings: settings,
        style: style,
        onDone: () { if (Navigator.of(c).canPop()) Navigator.of(c).pop(); },
      ),
    ));
