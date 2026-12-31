# 10 — TinyASR como modelo ligero en lugar de Canary

Fecha: 30-dic-2026. **Decisión: descartado por ahora.** Escribe mal los miles redondos («dos mil euros» → «200 €») y
en voz leída limpia es algo menos preciso que Canary y Parakeet. Es mucho más ligero y rápido, así que merece otra
prueba si corrigen las cifras (§6).

Medido en el PC de desarrollo (Windows, i5-10400F, 2 hilos). **Nada se ha probado en un móvil ni en ARM.** El PC no
estaba libre durante las medidas: las proporciones de velocidad valen, los valores absolutos son aproximados.

---

## 1. Qué es

[TelegramMessenger/TinyASR](https://huggingface.co/TelegramMessenger/TinyASR) (código en `dkaraush/tinyasr`, commit
`c2e03f2`): Zipformer pequeño, Apache-2.0 desde el 29-dic-2026. Hay dos formas de usarlo:

| | Nativa (Rust) | ONNX int8 con sherpa-onnx |
|---|---|---|
| Descarga | 32 MB (es, en, it, pt) + 2 MB de VAD | 69 MB **por idioma** (Canary: 207 MB, 4 idiomas) |
| Qué añade | Rust, NDK y JNI propio, también en la CI | Nada: el paquete español funciona con sherpa-onnx 1.13.8 en el PC |
| Francés y alemán | Otro paquete (32 MB) | Fallan al transcribir; necesitan el PR #4641, aún sin publicar en ninguna versión |

## 2. Material

- **Voz humana limpia en español:** MLS-es (210 clips), FLEURS-es (los 908 de test) y OpenSLR 74 (300, Puerto Rico).
- **Peticiones telefónicas:** MInDS-14 es-ES (150). Sus referencias son poco fiables: solo sirven para comparar.
- **Condiciones difíciles:** 100 de esos clips con banda telefónica, ruido a 10 y 5 dB, eco y «bolsillo» (sintéticos).
- **Voz sintética (Pablo y Laura):** 80 recordatorios, 40 respuestas cortas y 48 clips de cifras. Las cifras se
  añadieron después de ver el fallo en voz humana.

Canary y Parakeet, con los mismos ficheros y ajustes que la app. Otro agente recalculó los WER con su propio
normalizador y salieron iguales a 0,15 puntos en español.

## 3. Precisión

WER en % (menos es mejor). TinyASR es la versión nativa; la ONNX da lo mismo (6,79 frente a 6,70 en 341 clips).

| Conjunto | TinyASR | Canary | Parakeet |
|---|---|---|---|
| MLS-es, 150 clips | 8,1 | **4,3** | 6,3 |
| FLEURS-es, 905 clips (sin 3 con algún motor por encima del 100 %) | 4,9 | 4,1 | **3,7** |
| OpenSLR 74 | 6,5 | **5,4** | 5,5 |
| 12 audios largos troceados con el VAD de la app | 6,3 | 5,1 | **5,0** |
| MInDS, con el VAD de la app | **16,2** | 20,5 | 18,5 |

- La ventaja de Canary en MLS está inflada: se entrenó con MLS. En los otros dos conjuntos es de un punto.
- «ñ» exactas en voz leída: 93,8 / 97,6 / 96,6 %. Tildes: 90,5 / 95,4 / 93,3 % (TinyASR / Canary / Parakeet).
- Con ruido, TinyASR pierde frases enteras: 56 de 1 251 trozos vacíos, frente a 25 de Parakeet y 0 de Canary. A cambio
  no entra en bucles ni cambia de idioma, y aguanta mejor el eco que Parakeet.
- Respuestas cortas (sintéticas): 39 de 40 exactas, frente a 28 de Canary y 32 de Parakeet.

## 4. El fallo que lo descarta: los miles redondos

| Prueba | TinyASR nativa | Nativa sin su VAD | TinyASR ONNX | Canary | Parakeet |
|---|---|---|---|---|---|
| Miles redondos bien, voz humana (24 cifras, 13 frases distintas) | 11 | 17 | 16 | 22 | 20 |
| Miles redondos bien, voz sintética (26 clips) | 9 | 10 | **1** | 26 | 26 |

Ejemplos: «dos mil euros» → «200 €», «cien mil euros» → «1000 €» o «100 €», «sesenta mil kilómetros» → «600
kilómetros»; en voz humana, «40 000 habitantes» → «4000 habitantes». También encoge dígitos repetidos: «7777» → «77».

Las demás cifras salen normales (4500, 2500, 1100, 800). El fallo sigue con otros ajustes de búsqueda y con las dos
versiones, y hay avisos parecidos en italiano y kazajo (tinyasr #12 y #48): parece del modelo. No se nota al leer,
porque la frase queda correcta con otra cantidad, y ese texto alimenta tareas, recordatorios y datos. Es el mismo
criterio con el que se descartó FastConformer es-1424 (08 §4).

La muestra humana es pequeña: confirma que el fallo existe, no con qué frecuencia saldría en conversaciones reales.

## 5. Velocidad y memoria (46 trozos, 5 min de audio, en el PC)

| | TinyASR nativa | TinyASR ONNX | Canary | Parakeet |
|---|---|---|---|---|
| RTF | 0,04 | 0,05–0,07 | 0,20 | 0,14 |
| Pico de memoria del proceso (WS, MB) | 92 | 372 | 545 | 928 |

La ONNX llegó a 636 MB tras 100 minutos de audio: pierde buena parte de la ventaja en memoria.

## 6. Cuándo volver a mirarlo

Si sale un modelo nuevo, pasar primero estas frases: «Me deben dos mil euros», «La hipoteca son cien mil euros»,
«Son cuarenta mil euros en total», «El coche tiene veinte mil kilómetros», «El código es siete siete siete siete».
Si alguna falla, no seguir. Si pasan, usar la vía ONNX y tener en cuenta:

- `modelType = "transducer"` obligatorio con 1.13.8: vacío, sherpa-onnx llama a `_Exit` y **mata el proceso** sin
  excepción que capturar.
- Cada idioma es una descarga aparte: cambiar el idioma en Ajustes pasa a exigir otro modelo.
- Canary tendría que quedarse para francés y alemán hasta que sherpa-onnx publique el PR #4641.
- Los paquetes ONNX se declaran GPL-3.0; hay que indicar la licencia al darlos de alta en `ModelManager`.

## 7. Hallazgo aparte: fallos de Canary, ya corregidos en la app

Con el troceado de la app, en los 500 clips degradados Canary entró 6 veces en bucle («sí sí sí…») y 2 veces dejó
escapar el token `<|nodiarize|>`, que `cleanText` no quitaba. En los 150 clips MInDS sin degradar no hubo ninguno de los dos.
Afectaba a los móviles que usan Canary (menos de 6 GB de RAM).

Corregido el 31-dic-2026 en `cleanText`: quita los tokens `<|…|>` y deja una sola vez lo que se repite 10 o más veces
seguidas; si el trozo entero es un bucle, cuenta como nada dicho. Sobre 5 730 salidas guardadas de Canary y Parakeet cambia
23, todas con uno de los dos fallos, y respeta repeticiones reales («siete» seis veces, «sí, sí, sí, sí»).
Lo dicho en un trozo que era todo bucle no se recupera: Canary no lo transcribió (en las pruebas, hasta 19 s de voz).
