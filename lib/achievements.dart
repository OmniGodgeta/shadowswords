import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const MethodChannel _native = MethodChannel('shadowswords/native');

/// RV-44: RetroAchievements sign-in for the app's built-in emulator.
/// The password goes straight to RetroAchievements; only the login token it
/// returns is kept on the phone.
class RetroAchievementsTile extends StatefulWidget {
  const RetroAchievementsTile({super.key});

  @override
  State<RetroAchievementsTile> createState() => _RetroAchievementsTileState();
}

class _RetroAchievementsTileState extends State<RetroAchievementsTile> {
  String? _name;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    try {
      final n = await _native.invokeMethod<String>('raStatus');
      if (mounted) setState(() => _name = n);
    } catch (_) {}
  }

  Future<void> _signIn() async {
    final user = TextEditingController();
    final pass = TextEditingController();
    String? error;
    bool busy = false;
    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setD) => AlertDialog(
          title: const Text('Sign in to RetroAchievements'),
          content: SingleChildScrollView(child: Column(mainAxisSize: MainAxisSize.min, children: [
            const Text('Earn achievements in games played in the app. Your password goes only to RetroAchievements; '
                'the app keeps the sign-in token it sends back, never the password.'),
            const SizedBox(height: 12),
            TextField(controller: user, autofocus: true, autocorrect: false,
                decoration: const InputDecoration(labelText: 'Username')),
            TextField(controller: pass, obscureText: true, autocorrect: false, enableSuggestions: false,
                decoration: const InputDecoration(labelText: 'Password')),
            if (error != null) Padding(padding: const EdgeInsets.only(top: 10),
                child: Text(error!, style: TextStyle(color: Theme.of(ctx).colorScheme.error))),
          ])),
          actions: [
            TextButton(onPressed: busy ? null : () => Navigator.pop(ctx), child: const Text('Cancel')),
            FilledButton(
              onPressed: busy
                  ? null
                  : () async {
                      if (user.text.trim().isEmpty || pass.text.isEmpty) return;
                      setD(() { busy = true; error = null; });
                      try {
                        final r = await _native.invokeMapMethod<String, dynamic>(
                            'raLogin', {'user': user.text.trim(), 'pass': pass.text});
                        if (r?['ok'] == true) {
                          if (ctx.mounted) Navigator.pop(ctx);
                        } else {
                          setD(() { busy = false; error = (r?['msg'] as String?) ?? "Couldn't sign in"; });
                        }
                      } catch (e) {
                        setD(() { busy = false; error = "Couldn't sign in"; });
                      }
                    },
              child: Text(busy ? 'Signing in…' : 'Sign in'),
            ),
          ],
        ),
      ),
    );
    pass.clear();
    _refresh();
  }

  Future<void> _signOut() async {
    await _native.invokeMethod('raLogout');
    _refresh();
  }

  @override
  Widget build(BuildContext context) {
    final n = _name;
    return ListTile(
      leading: const Icon(Icons.emoji_events_rounded),
      title: const Text('RetroAchievements'),
      subtitle: Text(n == null ? 'Sign in to earn achievements in the app' : 'Signed in as $n · tap to sign out'),
      onTap: n == null ? _signIn : _signOut,
    );
  }
}
