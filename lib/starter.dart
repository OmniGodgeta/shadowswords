// RV-28: Start / Stop RetroVerse from the phone.
//
// RetroVerse is off at boot on purpose. A tiny always-on "starter" on the PC
// (gamelib server/retroverse-starter.mjs, reached through tailscale serve on
// https://<site host>:8719, tailnet only) can start or stop it. Start and Stop
// need the owner's RetroVerse sign-in, which the site hands to the app while
// the owner is signed in (settings.starterToken).
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:http/http.dart' as http;

import 'settings.dart';

class StarterResult {
  StarterResult(this.ok, this.message, {this.site, this.playing = 0});
  final bool ok;
  final String message;
  final bool? site;
  final int playing;
}

Uri _starterUri(AppSettings s, String path) {
  final site = Uri.parse(s.siteUrl);
  return Uri(scheme: 'https', host: site.host, port: 8719, path: path);
}

/// Is the site up? null when the starter can't be reached.
Future<bool?> starterSiteUp(AppSettings s) async {
  try {
    final r = await http.get(_starterUri(s, '/status')).timeout(const Duration(seconds: 6));
    if (r.statusCode != 200) return null;
    return (jsonDecode(r.body) as Map)['site'] == true;
  } catch (_) {
    return null;
  }
}

Future<StarterResult> starterAction(AppSettings s, String action, {bool force = false}) async {
  if (s.starterToken.isEmpty) {
    return StarterResult(false, 'Sign in as the owner on the site in this app once, then this button works.');
  }
  try {
    final r = await http
        .post(_starterUri(s, '/$action'),
            headers: {'x-ssw-auth': s.starterToken, 'content-type': 'application/json'},
            body: jsonEncode({'force': force}))
        .timeout(const Duration(minutes: 4));
    final d = jsonDecode(r.body) as Map;
    if (r.statusCode == 200) {
      final msg = action == 'start'
          ? (d['already'] == true ? 'RetroVerse is already on.' : 'RetroVerse is on.')
          : 'RetroVerse is off.';
      return StarterResult(true, msg, site: d['site'] as bool?);
    }
    return StarterResult(false, (d['error'] as String?) ?? 'The PC said no (${r.statusCode}).',
        playing: (d['playing'] as num?)?.toInt() ?? 0);
  } catch (_) {
    return StarterResult(false,
        "Couldn't reach the PC's starter. Is the PC on and Tailscale connected on this phone?");
  }
}

/// "Start RetroVerse" for the can't-reach screen. Shown only when the app has
/// the owner's sign-in.
class StartRetroVerseButton extends StatefulWidget {
  const StartRetroVerseButton({super.key, required this.settings, required this.onStarted});
  final AppSettings settings;
  final Future<void> Function() onStarted;

  @override
  State<StartRetroVerseButton> createState() => _StartRetroVerseButtonState();
}

class _StartRetroVerseButtonState extends State<StartRetroVerseButton> {
  bool _busy = false;
  String? _msg;

  Future<void> _start() async {
    setState(() { _busy = true; _msg = 'Starting RetroVerse on the PC…'; });
    final r = await starterAction(widget.settings, 'start');
    if (!mounted) return;
    setState(() { _busy = false; _msg = r.message; });
    if (r.ok) {
      // The site needs a moment to answer after its service starts.
      await Future.delayed(const Duration(seconds: 3));
      await widget.onStarted();
    }
  }

  @override
  Widget build(BuildContext context) {
    if (widget.settings.starterToken.isEmpty) return const SizedBox.shrink();
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        FilledButton.icon(
          onPressed: _busy ? null : _start,
          icon: _busy
              ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
              : const Icon(Icons.power_settings_new_rounded),
          label: const Text('Start RetroVerse'),
        ),
        if (_msg != null)
          Padding(
            padding: const EdgeInsets.only(top: 8),
            child: Text(_msg!, textAlign: TextAlign.center, style: Theme.of(context).textTheme.bodySmall),
          ),
      ],
    );
  }
}

/// Settings section: current state plus Start and Stop.
class StarterSettingsTile extends StatefulWidget {
  const StarterSettingsTile({super.key, required this.settings});
  final AppSettings settings;

  @override
  State<StarterSettingsTile> createState() => _StarterSettingsTileState();
}

class _StarterSettingsTileState extends State<StarterSettingsTile> {
  bool? _site;
  bool _busy = false;
  String? _msg;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    final up = await starterSiteUp(widget.settings);
    if (mounted) setState(() => _site = up);
  }

  Future<void> _do(String action, {bool force = false}) async {
    setState(() { _busy = true; _msg = action == 'start' ? 'Starting…' : 'Stopping…'; });
    final r = await starterAction(widget.settings, action, force: force);
    if (!mounted) return;
    setState(() { _busy = false; _msg = r.message; });
    if (!r.ok && r.playing > 0 && action == 'stop') {
      final yes = await showDialog<bool>(
        context: context,
        builder: (c) => AlertDialog(
          title: const Text('Someone is playing'),
          content: Text('${r.playing} playing right now. Stop RetroVerse anyway?'),
          actions: [
            TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('Cancel')),
            FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('Stop anyway')),
          ],
        ),
      );
      if (yes == true) return _do('stop', force: true);
    }
    await _refresh();
  }

  @override
  Widget build(BuildContext context) {
    final hasToken = widget.settings.starterToken.isNotEmpty;
    final state = _site == null ? "Can't reach the PC's starter" : (_site! ? 'RetroVerse is on' : 'RetroVerse is off');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        ListTile(
          leading: Icon(_site == true ? Icons.check_circle_rounded : Icons.power_settings_new_rounded),
          title: Text(state),
          subtitle: Text(hasToken
              ? (_msg ?? 'Start or stop RetroVerse on the PC from here.')
              : 'Sign in as the owner on the site in this app once to use these buttons.'),
          trailing: IconButton(icon: const Icon(Icons.refresh_rounded), onPressed: _busy ? null : _refresh),
        ),
        if (hasToken)
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16),
            child: Wrap(spacing: 8, children: [
              FilledButton(onPressed: _busy || _site == true ? null : () => _do('start'), child: const Text('Start RetroVerse')),
              OutlinedButton(onPressed: _busy || _site == false ? null : () => _do('stop'), child: const Text('Stop RetroVerse')),
            ]),
          ),
      ],
    );
  }
}
