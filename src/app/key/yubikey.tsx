import { router } from 'expo-router';
import { KeyRound } from 'lucide-react-native';
import { useEffect, useState } from 'react';
import { ActivityIndicator, Pressable, Text, TextInput, View } from 'react-native';
import RelaySsh, { type SecurityKeyState } from 'relay-ssh';

import { Button, Card, s, SectionLabel, Sheet, SheetHeader } from '@/components/ui';
import { asSshError, type SshError } from '@/lib/ssh';
import { useServers } from '@/store/servers';
import { C, mono } from '@/theme';

// Creates an SSH key on the YubiKey itself (the equivalent of `ssh-keygen -t ed25519-sk`), Android only.
export default function YubiKeyKey() {
  const { keys, generateSecurityKey } = useServers();
  const [name, setName] = useState(`yubikey${keys.some((k) => k.type.startsWith('sk-')) ? `_${keys.length + 1}` : ''}`);
  const [pin, setPin] = useState('');
  const [needPin, setNeedPin] = useState(false);
  const [busy, setBusy] = useState(false);
  const [state, setState] = useState<SecurityKeyState | null>(null);
  const [error, setError] = useState<SshError | null>(null);

  useEffect(() => {
    const sub = RelaySsh?.addListener('onSecurityKey', (e) => {
      if (e.sessionId === 'generate') setState(e.state === 'done' ? null : e.state);
    });
    return () => sub?.remove();
  }, []);

  async function create() {
    setBusy(true);
    setError(null);
    try {
      const key = await generateSecurityKey(name.trim() || 'yubikey', pin || undefined);
      router.replace(`/key/${key.id}`);
    } catch (e) {
      const err = asSshError(e);
      if (err.code === 'PIN_REQUIRED' || err.code === 'PIN_INVALID') setNeedPin(true);
      setError(err);
    } finally {
      setBusy(false);
      setState(null);
    }
  }

  const prompt = state === 'insert' ? 'Branche la YubiKey en USB-C…' : state === 'touch' ? 'Touche la YubiKey quand elle clignote…' : 'Connexion à la YubiKey…';

  return (
    <Sheet>
      <SheetHeader title="Clé YubiKey" subtitle={<Text style={s.muted}>La clé est créée dans la YubiKey et n’en sort jamais.</Text>} />

      <Card style={{ marginTop: 12, gap: 6 }}>
        <Text style={{ color: C.text }}>1. Branche ta YubiKey en USB-C.</Text>
        <Text style={{ color: C.text }}>2. Appuie sur « Créer la clé » et touche la YubiKey quand elle clignote.</Text>
        <Text style={{ color: C.text }}>3. Copie la clé publique dans ~/.ssh/authorized_keys du serveur.</Text>
        <Text style={[s.muted, { fontSize: 11 }]}>Android peut demander d’autoriser l’accès USB : accepte.</Text>
      </Card>

      <SectionLabel>Nom</SectionLabel>
      <Card style={{ paddingVertical: 4 }}>
        <TextInput value={name} onChangeText={setName} autoCapitalize="none" autoCorrect={false} placeholder="yubikey" placeholderTextColor={C.dim} style={{ color: C.text, fontFamily: mono, paddingVertical: 10 }} />
      </Card>

      {needPin && (
        <>
          <SectionLabel>Code PIN de la YubiKey</SectionLabel>
          <Card style={{ paddingVertical: 4 }}>
            <TextInput value={pin} onChangeText={setPin} secureTextEntry autoFocus keyboardType="number-pad" placeholder="PIN FIDO2" placeholderTextColor={C.dim} style={{ color: C.text, paddingVertical: 10 }} />
          </Card>
        </>
      )}

      {busy && (
        <Card style={[s.row, { marginTop: 16, gap: 10, borderColor: C.orange }]}>
          {state === 'touch' ? <KeyRound size={18} color={C.orange} /> : <ActivityIndicator color={C.orange} />}
          <Text style={{ color: C.orange, flex: 1 }}>{prompt}</Text>
        </Card>
      )}

      {error && !busy && (
        <Card style={{ marginTop: 16, borderColor: C.red }}>
          <Text style={{ color: C.red }}>{error.message}</Text>
          {error.code === 'PIN_REQUIRED' && <Text style={[s.muted, { fontSize: 12, marginTop: 4 }]}>Saisis le code PIN FIDO2 de la YubiKey puis réessaie.</Text>}
        </Card>
      )}

      <Button title={busy ? 'En attente de la YubiKey…' : error ? 'Réessayer' : 'Créer la clé'} style={{ marginTop: 20 }} onPress={busy ? undefined : create} />
      <View style={{ height: 4 }} />
      <Pressable onPress={() => router.back()} style={{ alignItems: 'center', padding: 12 }}>
        <Text style={s.muted}>Annuler</Text>
      </Pressable>
    </Sheet>
  );
}
