case "$1" in
    "~") root=$HOME ;;
    \~/*) root=$HOME/${1#??} ;;
    /*) root=$1 ;;
    *) exit 1 ;;
esac
command -v git >/dev/null || exit 1
cd -P "$root" || exit 1

# NUL separates the root and each path, remote and commit time, even for unusual filenames.
printf '%s\0' "$PWD"
find . -name .git -prune \( -type d -o -type f \) -exec sh -c '
    for marker do
        dir=${marker%/.git}
        git -C "$dir" rev-parse --git-dir >/dev/null 2>&1 || continue
        url=$(git -C "$dir" config --local --get remote.origin.url) || {
            remote=$(git -C "$dir" remote | head -n 1)
            url=$(git -C "$dir" config --local --get "remote.$remote.url")
        }
        # Only send the repository path. The authority can contain credentials.
        case "$url" in
            https://*/*|http://*/*|ssh://*/*|git://*/*)
                repo=${url#*://}
                repo=${repo#*/} ;;
            *://*|/*) repo= ;;
            *:*) repo=${url#*:} ;;
            *) repo= ;;
        esac
        repo=${repo%%[?#]*}
        repo=${repo%/}
        updated=$(GIT_NO_LAZY_FETCH=1 git -C "$dir" log -1 --format=%ct HEAD 2>/dev/null)
        printf "%s\0%s\0%s\0" "$dir" "${repo%.git}" "$updated"
    done
' sh {} + && printf '\0'
