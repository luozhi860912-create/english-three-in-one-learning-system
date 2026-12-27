package com.fishtts.reader.trilingual;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SecretStore {
    private static final String PREFS = "fish_private_config";
    private static final String KEY = "api_key_gcm";
    private static final String ALIAS = "fishtts_api_key_v1";
    private SecretStore() {}

    static void save(Context context, String value) throws Exception {
        String plain=normalize(value); if(plain.isEmpty())throw new IllegalArgumentException("API Key 不能为空");
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);SecretKey secret;
        if(ks.containsAlias(ALIAS))secret=((KeyStore.SecretKeyEntry)ks.getEntry(ALIAS,null)).getSecretKey();
        else {KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");generator.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());secret=generator.generateKey();}
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,secret);byte[] encrypted=cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));byte[] iv=cipher.getIV();byte[] bundle=new byte[iv.length+encrypted.length];System.arraycopy(iv,0,bundle,0,iv.length);System.arraycopy(encrypted,0,bundle,iv.length,encrypted.length);
        boolean committed=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString(KEY,Base64.encodeToString(bundle,Base64.NO_WRAP)).commit();
        if(!committed)throw new java.io.IOException("本机存储未能写入密钥，请检查设备剩余空间后重试");
        if(!plain.equals(loadStored(context)))throw new java.io.IOException("密钥已写入，但本机解密回读失败，请重新保存");
    }
    static String status(Context context) {
        if(!normalize(BuildConfig.FISHTTS_API_KEY).isEmpty())return "embedded";
        String blob=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(KEY,"");
        if(blob==null||blob.isEmpty())return "missing";
        return loadStored(context).isEmpty()?"unreadable":"configured";
    }
    static String load(Context context) {
        String stored=loadStored(context);if(!stored.isEmpty())return stored;
        return normalize(BuildConfig.FISHTTS_API_KEY);
    }
    static boolean isEmbedded(String value) {
        String embedded=normalize(BuildConfig.FISHTTS_API_KEY);
        return !embedded.isEmpty()&&embedded.equals(normalize(value));
    }
    private static String loadStored(Context context) {
        try {
            String stored=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(KEY,"");if(stored==null||stored.isEmpty())return "";
            byte[] bundle=Base64.decode(stored,Base64.NO_WRAP);if(bundle.length<=12)return "";byte[] iv=new byte[12],ciphertext=new byte[bundle.length-12];System.arraycopy(bundle,0,iv,0,12);System.arraycopy(bundle,12,ciphertext,0,ciphertext.length);
            KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);SecretKey secret=((KeyStore.SecretKeyEntry)ks.getEntry(ALIAS,null)).getSecretKey();Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,secret,new GCMParameterSpec(128,iv));return normalize(new String(cipher.doFinal(ciphertext),StandardCharsets.UTF_8));
        }catch(Exception ignored){return "";}
    }
    private static String normalize(String value){if(value==null)return "";return value.trim().replaceFirst("(?i)^Bearer\\s+","").trim();}
}
