# Arguments are the pane directory, operation, expected root and literal paths.
export LC_ALL=C GIT_OPTIONAL_LOCKS=0 GIT_TERMINAL_PROMPT=0 GIT_NO_LAZY_FETCH=1
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_EXTERNAL_DIFF
g() {
    git --literal-pathspecs -c core.fsmonitor=false -c diff.autoRefreshIndex=false "$@"
}
patch() {
    g diff --no-ext-diff --no-textconv --no-color --no-relative --find-renames "$@"
}
command -v git >/dev/null || { printf 'missing\0'; exit; }
cd -P "$1" || { printf 'directory\0'; exit; }
root=$(g rev-parse --show-toplevel && printf .) || { printf 'outside\0'; exit; }
# Strip only rev-parse's final newline, preserving any in the path itself.
root=${root%??}
cd -P "$root" || exit 1
if [ "$2" = status ]; then
    printf 'status\0%s\0' "$root"
    g status --porcelain=v2 --branch -z --untracked-files=all --find-renames || exit 1
    printf '\0'
    patch --cached --numstat -z || exit 1
    printf '\0'
    patch --numstat -z || exit 1
    printf '\0'
    exit
fi
[ "$root" = "$3" ] || { printf 'changed\0'; exit; }
op=$2
shift 3
if [ "$op" = counts ]; then
    printf 'counts\0'
    for file do
        [ -f "$file" ] || [ -L "$file" ] || continue
        patch --no-index --numstat -z -- /dev/null "./$file"
    done
    printf '\0'
    exit
fi
printf 'diff\0'
case "$op" in
    staged) patch --cached -- "$@" || exit 1 ;;
    unstaged) patch -- "$@" || exit 1 ;;
    base) patch --base -- "$@" || exit 1 ;;
    ours) patch --ours -- "$@" || exit 1 ;;
    theirs) patch --theirs -- "$@" || exit 1 ;;
    untracked)
        { [ -f "$1" ] || [ -L "$1" ]; } || exit 1
        patch --no-index -- /dev/null "./$1" || [ "$?" = 1 ] || exit 1 ;;
    *) exit 1 ;;
esac
printf '\0'
