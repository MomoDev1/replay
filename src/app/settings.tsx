import Constants from 'expo-constants';
import { router } from 'expo-router';
import { ChevronLeft, ChevronRight, KeyRound } from 'lucide-react-native';
import { useState } from 'react';
import { Alert, Platform, Pressable, ScrollView, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { Button, Card, Mono, s, SectionLabel, Segmented } from '@/components/ui';
import { asSshError } from '@/lib/ssh';
import type { SshKey } from '@/lib/types';
import { useServers } from '@/store/servers';
import { getIdleTimeout, IDLE_OPTIONS, setIdleTimeout, type IdleTimeout } from '@/store/session';
import { C } from '@/theme';

export default function Settings() {
  const [timeout, setTimeoutVal] = useState<IdleTimeout>(getIdleTimeout);
  const { keys, servers, generateKey } = useServers();
  const usage = (k: SshKey) => servers.filter((sv) => sv.auth === 'key' && sv.keyId === k.id).length;

  async function newKey() {
    try {
      const k = await generateKey(`relay_ed25519${keys.length ? `_${keys.length + 1}` : ''}`);
      router.push(`/key/${k.id}`);
    } catch (e) {
      Alert.alert('Génération impossible', asSshError(e).message);
    }
  }

  return (
    <SafeAreaView style={s.screen}>
      <ScrollView contentContainerStyle={{ padding: 16 }}>
        <Pressable onPress={() => router.back()} style={[s.row, { gap: 2 }]}>
          <ChevronLeft size={16} color={C.accent} />
          <Text style={{ color: C.accent }}>Serveurs</Text>
        </Pressable>
        <Text style={[s.h1, { marginTop: 4 }]}>Réglages</Text>

        <SectionLabel>Sécurité</SectionLabel>
        <Card style={{ padding: 0 }}>
          <View style={{ padding: 14, gap: 10 }}>
            <Text style={{ color: C.text }}>Déconnexion SSH automatique</Text>
            <Segmented
              options={IDLE_OPTIONS}
              value={timeout}
              onChange={(v) => {
                setTimeoutVal(v);
                setIdleTimeout(v);
              }}
            />
            <Text style={[s.muted, { fontSize: 11 }]}>
              {Platform.OS === 'android'
                ? 'Sans activité. Une notification reste affichée tant qu’une session est ouverte : elle permet à Hop de garder la connexion en arrière-plan.'
                : 'Sans activité, avec Hop à l’écran. iOS coupe les connexions peu après le passage en arrière-plan.'}
            </Text>
          </View>
          <View style={s.sep} />
          <View style={{ padding: 14, gap: 2 }}>
            <View style={[s.row, { justifyContent: 'space-between' }]}>
              <Text style={{ color: C.text }}>Confirmation production</Text>
              <Text style={s.muted}>Face ID</Text>
            </View>
            <Text style={[s.muted, { fontSize: 11 }]}>Enregistrer un fichier, annuler des modifications ou git reset sur un serveur prod</Text>
          </View>
        </Card>

        <SectionLabel>Comptes Git</SectionLabel>
        <Pressable onPress={() => router.push('/git/accounts')}>
          <Card style={[s.row, { padding: 14, gap: 10 }]}>
            <View style={{ flex: 1 }}>
              <Text style={{ color: C.text }}>GitHub et Bitbucket</Text>
              <Text style={[s.muted, { fontSize: 11 }]}>Jetons d’API pour gérer les pull requests</Text>
            </View>
            <ChevronRight size={14} color={C.dim} />
          </Card>
        </Pressable>

        <SectionLabel>Clés SSH</SectionLabel>
        <Card style={{ padding: 0 }}>
          {keys.length === 0 && <Text style={[s.muted, { padding: 14 }]}>Aucune clé. Génère-en une ou importe une clé existante.</Text>}
          {keys.map((k, i) => (
            <Pressable key={k.id} onPress={() => router.push(`/key/${k.id}`)} style={[s.row, { padding: 14, borderTopWidth: i ? 1 : 0, borderColor: C.border }]}>
              <View style={{ flex: 1 }}>
                <View style={[s.row, { gap: 6 }]}>
                  <Mono>{k.name}</Mono>
                  {k.type.startsWith('sk-') && (
                    <View style={[s.row, { gap: 3, backgroundColor: C.orangeBg, borderRadius: 4, paddingHorizontal: 5, paddingVertical: 1 }]}>
                      <KeyRound size={10} color={C.orange} />
                      <Text style={{ color: C.orange, fontSize: 10, fontWeight: '600' }}>YubiKey</Text>
                    </View>
                  )}
                </View>
                <Mono style={{ fontSize: 10, color: C.dim, marginTop: 2 }} numberOfLines={1}>
                  {k.type} · {k.fingerprint}
                </Mono>
              </View>
              <Text style={[s.muted, { fontSize: 12 }]}>
                {usage(k)} serveur{usage(k) > 1 ? 's' : ''}
              </Text>
            </Pressable>
          ))}
          <View style={s.sep} />
          <View style={s.row}>
            <Pressable onPress={newKey} style={{ flex: 1, padding: 12, alignItems: 'center' }}>
              <Text style={{ color: C.accent, fontWeight: '600' }}>+ Générer</Text>
            </Pressable>
            <Pressable onPress={() => router.push('/key/import')} style={{ flex: 1, padding: 12, alignItems: 'center' }}>
              <Text style={{ color: C.accent, fontWeight: '600' }}>Importer…</Text>
            </Pressable>
            {Platform.OS === 'android' && (
              <Pressable onPress={() => router.push('/key/yubikey')} style={{ flex: 1, padding: 12, alignItems: 'center' }}>
                <Text style={{ color: C.orange, fontWeight: '600' }}>+ YubiKey</Text>
              </Pressable>
            )}
          </View>
        </Card>

        <SectionLabel>YubiKey (clé de sécurité)</SectionLabel>
        <Card style={{ padding: 14, gap: 8 }}>
          {Platform.OS === 'android' ? (
            <>
              <Text style={{ color: C.text }}>Connexion SSH avec une YubiKey branchée en USB-C</Text>
              <Text style={[s.muted, { fontSize: 12 }]}>Branche ta YubiKey et crée une clé directement dessus : la clé privée ne quitte jamais la YubiKey.</Text>
              <Button title="Créer une clé sur la YubiKey" icon={<KeyRound size={16} color={C.text} />} variant="ghost" onPress={() => router.push('/key/yubikey')} />
              <Text style={[s.muted, { fontSize: 11, color: C.dim }]}>Tu peux aussi importer un fichier id_ed25519_sk créé avec ssh-keygen. Pas encore pris en charge : NFC.</Text>
            </>
          ) : (
            <Text style={s.muted}>Les clés YubiKey (ed25519-sk) ne sont prises en charge que sur Android pour l’instant.</Text>
          )}
        </Card>

        <SectionLabel>À propos</SectionLabel>
        <Card style={[s.row, { padding: 14, justifyContent: 'space-between' }]}>
          <Text style={{ color: C.text }}>Version</Text>
          <Mono style={{ color: C.muted }}>{`v${Constants.expoConfig?.version ?? '?'}`}</Mono>
        </Card>
      </ScrollView>
    </SafeAreaView>
  );
}
