# Registro de intentos: velocidad y precisión del salto de anuncio

Criterio de éxito: `tiempo: gesto empieza` cerca de 20 ms, `scroll exacto` con dur cercano a 30-60 ms y `precisión: error` dentro de 20 px.
Espacio variado: pausa antes del gesto, captura, duración por 100 px, pausa antes de soltar, sesgo de distancia.

| # | Variante probada | Resultado / evidencia | Causa del fallo | Descartada o pendiente |
|---|---|---|---|---|
| 1 | Duración distancia/2.5 (120-380 ms), pausa 60 ms, sin medir | Log 2026-12-31: scroll sin error medido; total ~450 ms | Sin medición no se sabe si hay sobrepaso | Reemplazada por 5 |
| 2 | Pausa de 140 ms antes del gesto para ver el difuminado | Añade 140 ms a cada salto | Pausa fija, no hace falta tanto | Reemplazada por 3 |
| 3 | Pausa de 16 ms (un cuadro) antes del gesto | build-22, pendiente de log | - | Pendiente |
| 4 | Captura con límite de 250 ms | Captura típica 70-85 ms | Límite demasiado holgado | Límite bajado a 150 ms (build-22) |
| 5 | Perfil que se ajusta solo por app (ScrollTuner): empieza en 24 ms/100 px, mín 60 ms, pausa 30 ms; acelera tras 2 aciertos y frena tras un fallo | build-22, pendiente de log | - | Pendiente |
| 6 | Distancia mínima 120 px | Anuncios más bajos que eso se pasaban | Piso fijo | Bajado a 40 px (build-22) |

## Laboratorio en emulador (Android 13, 720x1612)

| # | Variante | Resultado / evidencia | Causa del fallo | Estado |
|---|---|---|---|---|
| 7 | Pausa sin eventos antes de soltar (0-80 ms), como build-22 | 900 px pedidos movieron hasta 15272 px | Android calcula la velocidad con los MOVE y no con la pausa: lanzamiento | Descartada |
| 8 | Dedo quieto con MOVE cada 10 ms, 30 ms | error de -93 a +32 px | Pausa corta, queda velocidad | Descartada |
| 9 | Igual, 60 ms | error hasta -3894 px (retrocede) | Velocidad estimada invertida | Descartada |
| 10 | Igual, 100-160 ms | 100 y 120 ms: 0 a 14 px; 160 ms: hasta 56 px | - | Insuficiente al repetir (ver 13) |
| 11 | Arrastre con pausa en paginador (Reels) | muchas veces pages=0 | No hay velocidad para cambiar de página | Descartada; se usa ACTION_SCROLL_FORWARD |
| 12 | Calibración automática (ScrollTuner, build-22) | Reducía la pausa al "acertar"; la medida recortada leía 0 px al pasarse | Medida errónea | Eliminada |
| 13 | dur 60 / pausa 100 ms, 35 corridas | peor 56 px, 12/35 fuera de margen | Arrastre demasiado rápido, queda velocidad a veces | Descartada |
| 14 | dur 90 / pausa 120 ms | peor 56 px, 8/35 fuera | Igual | Descartada |
| 15 | dur 150 / pausa 120 ms | peor 32 px, 3/35 fuera | Igual | Descartada |
| 16 | dur 150 / pausa 160 ms | peor 30 px, 4/35 fuera | Más pausa no lo corrige | Descartada |
| 17 | dur 250 / pausa 120 ms | peor 0 px, 0/35 fuera | - | Elegida |
