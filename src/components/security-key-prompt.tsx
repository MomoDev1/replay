import { KeyRound } from 'lucide-react-native';
import { useEffect, useState, type RefObject } from 'react';
import { Text, TextInput, View } from 'react-native';
import RelaySsh, { type SecurityKeyEvent } from 'relay-ssh';

import { Button, Card, s } from '@/components/ui';
import { C, mono } from '@/theme';

/**
 * Shows what the YubiKey is waiting for while `authenticate` runs with a FIDO (`sk-`) key: plug it in,
 * type its PIN, touch it. `session` holds the session being authenticated (only known once `connect`
 * has resolved, hence a ref).
 */
export function SecurityKeyPrompt({ session }: { session: RefObject<string | null> }) {
  const [event, setEvent] = useState<SecurityKeyEvent | null>(null);
  const [pin, setPin] = useState('');

  useEffect(() => {
    const sub = RelaySsh?.addListener('onSecurityKey', (e) => {
      if (e.sessionId !== session.current) return;
      setEvent(e.state === 'done' ? null : e);
      if (e.state === 'pin') setPin('');
    });
    return () => sub?.remove();
  }, [session]);

  if (!event) return null;

  function answer(value: string | null) {
    if (!event) return;
    RelaySsh?.providePin(event.sessionId, value);
    setPin('');
    setEvent({ ...event, state: 'touch' });
  }

  if (event.state === 'pin') {
    const ok = pin.length >= 4;
    return (
      <Card style={{ marginTop: 16, borderColor: C.orange + '66', backgroundColor: C.orangeBg }}>
        <View style={[s.row, { gap: 10 }]}>
          <KeyRound size={18} color={C.orange} />
          <Text style={{ flex: 1, color: C.text }}>Code PIN de la YubiKey</Text>
        </View>
        {(event.wrongPin || event.retries != null) && (
          <Text style={{ color: event.wrongPin ? C.red : C.muted, fontSize: 12, marginTop: 8 }}>
            {event.wrongPin ? 'Code PIN incorrect. ' : ''}
            {event.retries != null ? `${event.retries} essai${event.retries > 1 ? 's' : ''} restant${event.retries > 1 ? 's' : ''}.` : ''}
          </Text>
        )}
        <TextInput
          value={pin}
          onChangeText={setPin}
          autoFocus
          secureTextEntry
          autoCapitalize="none"
          autoCorrect={false}
          onSubmitEditing={() => ok && answer(pin)}
          placeholder="PIN"
          placeholderTextColor={C.dim}
          style={{ color: C.text, fontFamily: mono, marginTop: 10, paddingVertical: 10, paddingHorizontal: 12, borderWidth: 1, borderColor: C.border, borderRadius: 8 }}
        />
        <View style={[s.row, { gap: 8, marginTop: 10 }]}>
          <Button title="Annuler" variant="ghost" style={{ flex: 1 }} onPress={() => answer(null)} />
          <Button title="Valider" style={{ flex: 1, opacity: ok ? 1 : 0.5 }} onPress={() => ok && answer(pin)} />
        </View>
      </Card>
    );
  }

  return (
    <Card style={{ marginTop: 16, borderColor: C.orange + '66', backgroundColor: C.orangeBg }}>
      <View style={[s.row, { gap: 10 }]}>
        <KeyRound size={18} color={C.orange} />
        <Text style={{ flex: 1, color: C.text }}>{event.state === 'insert' ? 'Branche ta YubiKey en USB-C…' : 'Touche ta YubiKey pour confirmer'}</Text>
      </View>
    </Card>
  );
}
