import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const MethodChannel _native = MethodChannel('shadowswords/native');

/// RV-43: games kept on this phone. They play without the PC; saves made
/// offline upload the next time a game reaches the PC.
class OfflineGamesScreen extends StatefulWidget {
  const OfflineGamesScreen({super.key});

  @override
  State<OfflineGamesScreen> createState() => _OfflineGamesScreenState();
}

class _OfflineGamesScreenState extends State<OfflineGamesScreen> with WidgetsBindingObserver {
  List<Map<String, dynamic>> _games = [];
  int _bytes = 0;
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _load();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  // Back from a game: its saves may now be waiting to upload.
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && mounted) _load();
  }

  Future<void> _load() async {
    try {
      final raw = await _native.invokeMethod<String>('offlineList') ?? '{}';
      final d = jsonDecode(raw) as Map<String, dynamic>;
      setState(() {
        _games = [for (final g in (d['games'] as List? ?? [])) Map<String, dynamic>.from(g as Map)];
        _bytes = (d['bytes'] as num?)?.toInt() ?? 0;
        _loading = false;
      });
    } catch (_) {
      setState(() => _loading = false);
    }
  }

  String _mb(num b) => b >= 1 << 30 ? '${(b / (1 << 30)).toStringAsFixed(1)} GB' : '${(b / (1 << 20)).round()} MB';

  String _console(Map<String, dynamic> g) {
    final cfg = g['cfg'] as Map? ?? {};
    final n = (cfg['sysName'] as String?) ?? '';
    return n.isNotEmpty ? n : (g['sys'] as String? ?? '').toUpperCase();
  }

  Future<void> _play(Map<String, dynamic> g) async {
    await _native.invokeMethod('offlinePlay', {'sys': g['sys'], 'file': g['file']});
  }

  Future<void> _remove(Map<String, dynamic> g) async {
    final pending = g['pending'] == true;
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text('Remove ${g['title']}?'),
        content: Text(pending
            ? 'Progress made offline hasn\'t reached the PC yet. Removing it now loses that progress. Play it once while connected to upload it first.'
            : 'It stays on the PC with your saves. You can keep it on this phone again any time.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('Remove')),
        ],
      ),
    );
    if (ok != true) return;
    await _native.invokeMethod('offlineRemove', {'sys': g['sys'], 'file': g['file']});
    _load();
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    return Scaffold(
      appBar: AppBar(
        title: const Text('Games on this phone'),
        bottom: _games.isEmpty
            ? null
            : PreferredSize(
                preferredSize: const Size.fromHeight(24),
                child: Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Text('${_games.length} game${_games.length == 1 ? '' : 's'} · ${_mb(_bytes)}', style: t.textTheme.bodySmall),
                ),
              ),
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : _games.isEmpty
              ? const Center(
                  child: Padding(
                    padding: EdgeInsets.all(32),
                    child: Text(
                      'No games on this phone yet.\n\nWhile playing a game, open its menu (✕ or the MENU button) and choose "Keep on this phone". It will then play here even when the PC is off or you have no connection.',
                      textAlign: TextAlign.center,
                    ),
                  ),
                )
              : GridView.builder(
                  padding: const EdgeInsets.all(12),
                  gridDelegate: const SliverGridDelegateWithMaxCrossAxisExtent(
                    maxCrossAxisExtent: 180, childAspectRatio: 0.62, crossAxisSpacing: 12, mainAxisSpacing: 12),
                  itemCount: _games.length,
                  itemBuilder: (c, i) {
                    final g = _games[i];
                    final cover = g['cover'] as String? ?? '';
                    return Card(
                      clipBehavior: Clip.antiAlias,
                      child: InkWell(
                        autofocus: i == 0,
                        onTap: () => _play(g),
                        onLongPress: () => _remove(g),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: [
                            Expanded(
                              child: cover.isNotEmpty
                                  ? Image.file(File(cover), fit: BoxFit.cover,
                                      errorBuilder: (_, __, ___) => const Icon(Icons.videogame_asset_rounded, size: 48))
                                  : const Icon(Icons.videogame_asset_rounded, size: 48),
                            ),
                            Padding(
                              padding: const EdgeInsets.fromLTRB(8, 6, 4, 0),
                              child: Text(g['title'] as String? ?? '', maxLines: 2, overflow: TextOverflow.ellipsis, style: t.textTheme.bodyMedium),
                            ),
                            Row(children: [
                              Expanded(
                                child: Padding(
                                  padding: const EdgeInsets.only(left: 8),
                                  child: Text(
                                    '${_console(g)} · ${_mb((g['size'] as num?) ?? 0)}${g['pending'] == true ? ' · ⟳ save to upload' : ''}',
                                    maxLines: 2, overflow: TextOverflow.ellipsis, style: t.textTheme.bodySmall),
                                ),
                              ),
                              IconButton(
                                tooltip: 'Remove from this phone',
                                icon: const Icon(Icons.delete_outline_rounded, size: 20),
                                onPressed: () => _remove(g),
                              ),
                            ]),
                          ],
                        ),
                      ),
                    );
                  },
                ),
    );
  }
}
