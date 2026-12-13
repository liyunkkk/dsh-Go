import 'package:dsh_app/pets/pet_prefs.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  Future<ProviderContainer> loaded(Map<String, Object> values) async {
    SharedPreferences.setMockInitialValues(values);
    final container = ProviderContainer();
    addTearDown(container.dispose);
    container.listen(petPrefsProvider, (_, _) {});
    await pumpEventQueue();
    expect(container.read(petPrefsProvider).loaded, isTrue);
    return container;
  }

  test('retired overlay keys leave the chosen pixel pet and its size intact', () async {
    final c = await loaded({
      'pet.pack': 'pink-fish',
      'pet.size': 'custom',
      'pet.custom_height': 45.0,
      'pet.quiet': true,
      'pet.overlay_renderer': 'companion',
      // Some old or corrupt installations kept a different value type here.
      'pet.overlay_framing': 3,
    });
    final prefs = c.read(petPrefsProvider);
    expect(prefs.packId, 'pink-fish');
    expect(prefs.bodyHeight, 45.0);
    expect(prefs.quiet, isTrue);
    await c.read(petPrefsProvider.notifier).setQuiet(false);
    final disk = await SharedPreferences.getInstance();
    expect(disk.getString('pet.pack'), 'pink-fish');
    expect(disk.getBool('pet.quiet'), isFalse);
    // Ignoring a discontinued setting does not erase data during startup or an ordinary edit.
    expect(disk.getString('pet.overlay_renderer'), 'companion');
    expect(disk.getInt('pet.overlay_framing'), 3);
  });
}
