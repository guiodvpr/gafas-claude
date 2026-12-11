#!/bin/bash
# ─────────────────────────────────────────────────────────────────────────────
# Manda screenshots del Mac a Work (Gafas + Claude) por tu Wi-Fi.
#
# Son los píxeles reales de la pantalla (screencapture), no una foto de la pantalla.
# El celular los recibe solo con la contraseña (token) que muestra Work → Ajustes.
#
# Uso:
#   ./enviar-captura.sh configurar <IP> <TOKEN>   una vez (cópialo de Work → Ajustes)
#   ./enviar-captura.sh                            pantalla completa → al celular
#   ./enviar-captura.sh area                       eliges un área con el mouse
#   ./enviar-captura.sh ventana                    eliges una ventana
#   ./enviar-captura.sh escuchar                   se queda esperando: el botón
#                                                  "Screenshot" del celular dispara la captura
#   ./enviar-captura.sh probar                     revisa que el celular responda
#
# Atajo de teclado: app Atajos → nuevo atajo → "Ejecutar script de shell" con la ruta
# de este archivo (y "area" si quieres) → Detalles → "Añadir atajo de teclado".
#
# La primera vez macOS pide permiso de "Grabación de pantalla" para Terminal (o Atajos).
# Sin ese permiso las capturas salen solo con el fondo de pantalla.
# ─────────────────────────────────────────────────────────────────────────────
set -u
CONFIG="$HOME/.gafas-work"
PUERTO=8787

if [ "${1:-}" = "configurar" ]; then
  if [ -z "${2:-}" ] || [ -z "${3:-}" ]; then
    echo "Uso: $0 configurar <IP> <TOKEN>"; exit 1
  fi
  printf 'GAFAS_IP=%s\nGAFAS_TOKEN=%s\n' "$2" "$3" > "$CONFIG"
  chmod 600 "$CONFIG"
  echo "Listo. Guardado en $CONFIG"
  exec "$0" probar
fi

[ -f "$CONFIG" ] && . "$CONFIG"
GAFAS_IP="${GAFAS_IP:-}"
GAFAS_TOKEN="${GAFAS_TOKEN:-}"
if [ -z "$GAFAS_IP" ] || [ -z "$GAFAS_TOKEN" ]; then
  echo "Falta configurar: $0 configurar <IP> <TOKEN>  (los ves en Work → Ajustes)"; exit 1
fi
BASE="http://$GAFAS_IP:$PUERTO"

capturar_y_mandar() {
  local modo="${1:-pantalla}"
  local tmp; tmp="$(mktemp -d)"
  local png="$tmp/captura.png" jpg="$tmp/captura.jpg"
  case "$modo" in
    area)    screencapture -x -i "$png" ;;
    ventana) screencapture -x -i -w "$png" ;;
    *)       screencapture -x -m "$png" ;;
  esac
  if [ ! -s "$png" ]; then echo "Captura cancelada."; rm -rf "$tmp"; return 1; fi
  # 1568 px es lo máximo que Claude aprovecha; más grande solo tarda más en viajar
  sips -s format jpeg -s formatOptions 85 -Z 1568 "$png" --out "$jpg" >/dev/null 2>&1 || cp "$png" "$jpg"
  local respuesta
  respuesta="$(curl -s -m 20 -H "X-Token: $GAFAS_TOKEN" -H "Content-Type: image/jpeg" --data-binary @"$jpg" "$BASE/captura")"
  rm -rf "$tmp"
  if [ "$respuesta" = "Recibida" ]; then
    echo "Enviada al celular."
  else
    echo "El celular no la recibió (${respuesta:-sin respuesta}). ¿Misma red Wi-Fi y Work abierto?"
    return 1
  fi
}

case "${1:-pantalla}" in
  probar)
    if [ "$(curl -s -m 5 -H "X-Token: $GAFAS_TOKEN" "$BASE/estado")" = "ok" ]; then
      echo "El celular responde en $BASE"
    else
      echo "No hay respuesta en $BASE. Revisa: misma red, 'Recibir del Mac' prendido y la app abierta."
      echo "Si la red es de oficina, puede que bloquee el tráfico entre equipos; prueba con el hotspot del celular."
      exit 1
    fi
    ;;
  escuchar)
    echo "Esperando pedidos del celular (Ctrl+C para salir)…"
    while true; do
      pedido="$(curl -s -m 60 -H "X-Token: $GAFAS_TOKEN" "$BASE/pedido")"
      case "$pedido" in
        captura) capturar_y_mandar pantalla ;;
        nada) ;;
        *) sleep 5 ;; # el celular no responde: reintenta en un rato
      esac
    done
    ;;
  area|ventana|pantalla) capturar_y_mandar "${1:-pantalla}" ;;
  *) echo "Opciones: configurar, probar, escuchar, area, ventana (o nada: pantalla completa)"; exit 1 ;;
esac
