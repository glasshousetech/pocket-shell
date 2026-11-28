# >>> Pocket Shell tab resume (glasshousetech/pocket-shell scripts/server) >>>
# A Pocket Shell tab whose tmux session was lost (server restart) resumes the agent
# conversation it was running. Only the first pane of a just-created
# agents-<GHT_TAB_ID> session asks; ght-tab-resume decides, once per loss.
if [[ $- == *i* && -n ${TMUX:-} && -n ${GHT_TAB_ID:-} && -z ${GHT_TAB_RESUME_CHECKED:-} && -x $HOME/.local/bin/ght-tab-resume ]]; then
  export GHT_TAB_RESUME_CHECKED=1
  mapfile -d '' -t _ght_resume < <("$HOME/.local/bin/ght-tab-resume" claim)
  if (( ${#_ght_resume[@]} >= 3 )); then
    printf '\n[Pocket Shell] This tab lost its session (server restart). Resuming its %s conversation%s.\n[Pocket Shell] Exit the agent to get a normal shell.\n\n' \
      "${_ght_resume[0]}" "${_ght_resume[3]:+: ${_ght_resume[3]}}"
    [[ ${_ght_resume[0]} == claude && ${_ght_resume[1]} == "$HOME" ]] &&
      printf '[Pocket Shell] Claude asks whether to trust your home folder first, as it always does there: choose Yes.\n\n'
    if cd -- "${_ght_resume[1]}"; then
      case ${_ght_resume[0]} in
        claude) claude --resume "${_ght_resume[2]}" ;;
        codex) codex resume "${_ght_resume[2]}" ;;
      esac
    fi
  fi
  unset _ght_resume
fi
# <<< Pocket Shell tab resume <<<
