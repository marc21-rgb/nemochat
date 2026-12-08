# Lee solo la cabecera de un .gguf (primeros MB) e imprime los metadatos del tokenizador/plantilla.
import struct, sys
data = open(sys.argv[1], 'rb').read()
print("bytes leídos:", len(data))
p = 0
def u32():
    global p; v = struct.unpack_from('<I', data, p)[0]; p += 4; return v
def u64():
    global p; v = struct.unpack_from('<Q', data, p)[0]; p += 8; return v
def string():
    global p; n = u64(); s = data[p:p+n].decode('utf-8', 'replace'); p += n; return s
SIZES = {0:1,1:1,2:2,3:2,4:4,5:4,6:4,7:1,10:8,11:8,12:8}
FMT = {0:'<B',1:'<b',2:'<H',3:'<h',4:'<I',5:'<i',6:'<f',7:'<?',10:'<Q',11:'<q',12:'<d'}
def value(t, keep=False):
    global p
    if t == 8: return string()
    if t in FMT:
        v = struct.unpack_from(FMT[t], data, p)[0]; p += SIZES[t]; return v
    if t == 9:
        et = u32(); n = u64()
        if et == 8:
            out = [] if keep else None
            for _ in range(n):
                s = string()
                if keep: out.append(s)
            return out if keep else f"<array de {n} textos>"
        p += SIZES[et] * n
        return f"<array de {n}>"
    raise ValueError(f"tipo {t}")
assert data[:4] == b'GGUF', "no es GGUF"
p = 4; ver = u32(); nt = u64(); nkv = u64()
print("versión", ver, "tensores", nt, "claves", nkv)
tokens = None; kv = {}
try:
    for _ in range(nkv):
        k = string(); t = u32()
        keep = (k == 'tokenizer.ggml.tokens')
        v = value(t, keep)
        if keep: tokens = v
        else: kv[k] = v
except Exception as e:
    print("(cabecera truncada:", e, ")")
for k in sorted(kv):
    if k == 'tokenizer.chat_template': continue
    s = str(kv[k]); print(f"{k} = {s[:160]}")
if tokens:
    for k in ('tokenizer.ggml.bos_token_id','tokenizer.ggml.eos_token_id','tokenizer.ggml.eot_token_id','tokenizer.ggml.padding_token_id'):
        if k in kv and 0 <= kv[k] < len(tokens): print(f"{k}: {kv[k]} -> {tokens[kv[k]]!r}")
    print("tokens con 'turn', 'im_', 'channel' o 'think':", [t for t in tokens if any(x in t for x in ('turn','im_start','im_end','channel','think'))][:40])
    print("token de salto de línea presente:", '\n' in tokens, '\n\n' in tokens, '<0x0A>' in tokens)
print("=== PLANTILLA DE CHAT ===")
print(kv.get('tokenizer.chat_template', '(no hay plantilla en el archivo)'))
print("=== FIN PLANTILLA ===")
