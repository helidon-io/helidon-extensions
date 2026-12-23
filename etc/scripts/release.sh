#!/bin/bash
#
# Copyright (c) 2018, 2026 Oracle and/or its affiliates.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

set -o pipefail || true  # trace ERR through pipes
set -o errtrace || true # trace ERR through commands and functions
set -o errexit || true  # exit the script if any statement returns a non-true return value

on_error(){
  CODE="${?}" && \
  set +x && \
  printf "[ERROR] Error(code=%s) occurred at %s:%s command: %s\n" \
    "${CODE}" "${BASH_SOURCE[0]}" "${LINENO}" "${BASH_COMMAND}" >&2
}
trap on_error ERR

# Path to this script
if [ -h "${0}" ] ; then
  SCRIPT_PATH="$(readlink "${0}")"
else
  # shellcheck disable=SC155
  SCRIPT_PATH="${0}"
fi
readonly SCRIPT_PATH

# Path to the root of the workspace
# shellcheck disable=SC2046
WS_DIR=$(CDPATH='' cd -- $(dirname -- "${SCRIPT_PATH}") ; cd -- ../.. ; pwd -P)
readonly WS_DIR
readonly MAVEN_REPO_URL="${MAVEN_REPO_URL:-https://repo1.maven.org/maven2}"

usage(){
    cat <<EOF

DESCRIPTION: Helidon Extensions Release Script

USAGE:

$(basename "${0}") update_version --extension=ID --version=V
$(basename "${0}") update_version --extension-set=FILE --version=V
$(basename "${0}") create_tag

  --version=V
        The version to use.

  --extension=ID
        The directory under extensions, e.g. eureka or messaging/kafka.

  --extension-set=FILE
        Read extension IDs from FILE, one per line. Blank lines and # comments
        are allowed. Relative paths are resolved from the current directory.

  --help
        Prints the usage and exits.

  CMD:

    update_version
        Update the version in the workspace

    create_tag
        Create and push a release tag. A sets/NAME/release-VERSION branch
        selects extensions from etc/releases/NAME.txt, one ID per line.
EOF
}

# parse command line args
while (( ${#} > 0 )); do
  case ${1} in
  "--version="*)
    VERSION=${1#*=}
    shift
    ;;
  "--extension="*)
    EXTENSION_ID=${1#*=}
    shift
    ;;
  "--extension-set="*)
    EXTENSION_SET=${1#*=}
    shift
    ;;
  "--help")
    usage
    exit 0
    ;;
  "update_version"|"create_tag")
    COMMAND="${1}"
    shift
    ;;
  *)
    echo "ERROR: unknown argument ${1}" >&2
    usage >&2
    exit 1
    ;;
  esac
done
readonly COMMAND

# copy stdout as fd 6 and redirect stdout to stderr
# this allows us to use fd 6 for returning data
exec 6>&1 1>&2

load_extension_set() {
  local release_file extensions
  release_file="${1}"
  if [ ! -f "${release_file}" ] ; then
    echo "ERROR: missing release-set file ${release_file}" >&2
    return 1
  fi
  extensions=$(awk '
    { sub(/#.*/, ""); gsub(/^[[:space:]]+|[[:space:]]+$/, "") }
    NF { printf "%s%s", separator, $0; separator="," }
  ' "${release_file}") || return 1
  if [ -z "${extensions}" ] ; then
    echo "ERROR: release set ${release_file} is empty" >&2
    return 1
  fi
  "${WS_DIR}/etc/scripts/resolve.sh" --extensions "${extensions}" > /dev/null || return 1
  printf '%s\n' "${extensions}"
}

if [ "${EXTENSION_SET+x}" = x ] && [ "${EXTENSION_ID+x}" = x ] ; then
  echo "ERROR: use either --extension or --extension-set" >&2
  exit 1
fi
EXTENSIONS=""

case ${COMMAND} in
"update_version")
  if [ -z "${VERSION}" ] ; then
    echo "ERROR: version required" >&2
    usage
    exit 1
  fi
  if [ "${EXTENSION_SET+x}" = x ] ; then
    EXTENSIONS=$(load_extension_set "${EXTENSION_SET}")
  elif [ -n "${EXTENSION_ID:-}" ] ; then
    if [[ "${EXTENSION_ID}" == *,* ]] ; then
      echo "ERROR: --extension requires a single extension ID" >&2
      exit 1
    fi
    EXTENSIONS="${EXTENSION_ID}"
    "${WS_DIR}/etc/scripts/resolve.sh" --extensions "${EXTENSIONS}" > /dev/null
  else
    echo "ERROR: --extension or --extension-set required" >&2
    usage
    exit 1
  fi
  ;;
"create_tag")
  if [ "${EXTENSION_SET+x}" = x ] || [ "${EXTENSION_ID+x}" = x ] ; then
    echo "ERROR: create_tag selects extensions from the release branch" >&2
    exit 1
  fi
  ;;
"")
  echo "ERROR: no command provided" >&2
  usage
  exit 1
  ;;
*)
  echo "ERROR: unknown command ${COMMAND}" >&2
  usage
  exit 1
  ;;
esac

resolve_extension() {
  local branch_name extension
  branch_name="$(git -C "${WS_DIR}" branch --show-current)"
  if [[ "${branch_name}" == */release-* ]] ; then
    extension="${branch_name%/release-*}"
    if [ -f "${WS_DIR}/extensions/${extension}/bom/pom.xml" ] ; then
      echo "${extension}"
    else
      echo "ERROR: unknown extension ${extension}" >&2
      exit 1
    fi
  else
    echo "ERROR: release branch must match <extension>/release-* (found ${branch_name})" >&2
    exit 1
  fi
}

# arg1: url
download() {
  local status file
  file=$(mktemp)

  if ! status=$(curl -sSL --retry 3 --write-out "%{http_code}" --output "${file}" "${1}") ; then
    status=-1
  fi
  echo "${status} ${file}"
}

# arg1: file
checksum() {
  if command -v md5sum > /dev/null 2>&1 ; then
    md5sum "${1}" | awk '{print $1}' | tr '[:upper:]' '[:lower:]'
  else
    md5 -q "${1}" | tr '[:upper:]' '[:lower:]'
  fi
}

# arg1: pom file
gav() {
  awk '
    BEGIN {
      FS="[<>]"; in_parent=0
    }
    /<parent>/ {in_parent=1; next}
    in_parent && /<groupId>/ {parent_group_id=$3}
    in_parent && /<version>/ {parent_version=$3}
    /<\/parent>/ {in_parent=0; next}
    /<project[ >]/ || /<modelVersion>/ {next}
    !in_parent && /<groupId>/ {group_id=$3}
    !in_parent && /<artifactId>/ {artifact_id=$3}
    !in_parent && /<version>/ {version=$3}
    !in_parent && /<[[:alpha:]][^>]*>/ && $2 !~ /^(groupId|artifactId|version)$/ { exit }
    END {
      if (group_id == "") {
        group_id=parent_group_id
      }
      if (version == "") {
        version=parent_version
      }
      if (group_id == "" || artifact_id == "" || version == "") {
        exit 1
      }
      print group_id, artifact_id, version
    }
  ' "${1}"
}

# arg1: pom file
parent_gav() {
  awk -F'[<>]' '
    /<parent>/ { in_parent = 1 }
    /<\/parent>/ {
      print group_id, artifact_id, version
      exit 0
    }
    in_parent && $2 == "groupId"    { group_id = $3 }
    in_parent && $2 == "artifactId" { artifact_id = $3 }
    in_parent && $2 == "version"    { version = $3 }
  ' "${1}"
}

# arg1: pom file
# arg2: version
set_project_version() {
  echo "Updating version ${1}" >&2
  awk -F'[<>]' -v version="${2}" '
    function name(s) {
      sub(/^[[:space:]]*\//, "", s)
      sub(/[[:space:]\/].*/, "", s)
      return s
    }
    depth == 1 && name($2) == "version" {
      sub(/>[^<]+</, ">" version "<")
    }
    { print }
    {
      for (i = 2; i <= NF; i += 2) {
        tag = $i
        sub(/^[[:space:]]+|[[:space:]]+$/, "", tag)
        if (tag == "" || tag ~ /^(!--|\?|!)/) continue
        if (tag ~ /^\//) depth--
        else if (tag !~ /\/$/) depth++
      }
    }
  ' "${1}" > "${1}.tmp"
   mv "${1}.tmp" "${1}"
}

# arg1: pom file
# arg2: version
set_parent_version(){
  echo "Updating parent ${1}" >&2
  awk -F'[<>]' -v version="${2}" '
    /<parent>/ { in_parent = 1 }
    in_parent && $2 == "version" {
      sub(/>[^<]+</, ">" version "<")
      in_parent = 0
    }
    { print }
    ' "${1}" > "${1}.tmp"
  mv "${1}.tmp" "${1}"
}

# arg1: pom file
# arg2: property name
# arg3: property value
set_property() {
  if grep -q "<${2}>" "${1}" ; then
    echo "Updating ${2} ${1}" >&2
    awk -F'[<>]' -v property="${2}" -v value="${3}" '
      $2 == property {
        sub(/>[^<]*</, ">" value "<")
      }
      { print }
    ' "${1}" > "${1}.tmp"
     mv "${1}.tmp" "${1}"
   fi
}

# arg1: pom file
# arg2: comma-separated modules
set_modules() {
  echo "Updating modules ${1}" >&2
  awk -v modules="${2}" '
    /<modules>/ {
      print
      count = split(modules, selected, ",")
      for (module_index = 1; module_index <= count; module_index++) {
        print "        <module>" selected[module_index] "</module>"
      }
      in_modules = 1
      next
    }
    /<\/modules>/ {
      in_modules = 0
      print
      next
    }
    !in_modules { print }
  ' "${1}" > "${1}.tmp"
  mv "${1}.tmp" "${1}"
}

# arg1: group_id
# arg2: artifact_id
resolve_latest_version() {
  # download maven-metadata.xml
  read -r status file < <(download "${MAVEN_REPO_URL%/}/${1//.//}/${2}/maven-metadata.xml")
  if [ "${status}" = "200" ] ; then
    # parse and resolve the latest version
    awk '
      BEGIN {FS="[<>]"}
      /<release>/ && $3 !~ /-SNAPSHOT$/ {release=$3}
      /<version>/ && $3 !~ /-SNAPSHOT$/ {version=$3}
      END {
        if (release != "") {
          print release
        } else if (version != "") {
          print version
        }
      }
    ' "${file}"
  fi
}

# arg1: group_id
# arg2: artifact_id
# arg3: version
remote_md5() {
  read -r status file < <(download "${MAVEN_REPO_URL%/}/${1//.//}/${2}/${3}/${2}-${3}.pom.md5")
  if [ "${status}" = "200" ] ; then
    awk '{print $1}' "${file}" | tr '[:upper:]' '[:lower:]'
  fi
}

# arg1: pom file
resolve_pom_release_version() {
  local changed latest_version resolved_version projection projection_md5 remote_md5

  # read pom coordinates
  read -r group_id artifact_id version < <(gav "${WS_DIR}/${1}")

  # parse and resolve the latest version
  latest_version=$(resolve_latest_version "${group_id}" "${artifact_id}")
  if [ -n "${latest_version}" ] ; then

    # make a projection of the pom
    projection=$(mktemp)
    cp "${WS_DIR}/${1}" "${projection}"
    set_project_version "${projection}" "${latest_version}"

    # get the checksums
    projection_md5=$(checksum "${projection}")
    remote_md5=$(remote_md5 "${group_id}" "${artifact_id}" "${latest_version}")

    if [ "${projection_md5}" = "${remote_md5}" ] ; then
      # projection matches latest release
      # pom does not need to release
      resolved_version="${latest_version}"
      changed="false"
    else
      # projection does not match latest release
      # pom needs to be released
      resolved_version="${latest_version%%-*}"
      resolved_version="${resolved_version%.*}.$((${resolved_version##*.}+1))"
      changed="true"
    fi
  else
    resolved_version="${version%%-*}"
    changed="true"
  fi

  echo "${resolved_version} ${changed}"
}

update_parents() {
  local poms

  # update parent and project poms
  for i in "parent/pom.xml" "pom.xml"; do
    read -r _ artifact_id _ < <(gav "${WS_DIR}/${i}")
    echo "Processing parent ${artifact_id}" >&2

    # resolve the version
    read -r version changed < <(resolve_pom_release_version "${i}")

    # update the version
    set_project_version "${WS_DIR}/${i}" "${version}"

    # add the pom to the result list
    if [ "${changed}" = "true" ] ; then
      if [ -n "${poms}" ] ; then
        poms="${poms},${i}"
      else
        poms="${i}"
      fi
    fi

    # update parent references
    while read -r pom; do
      if [ -n "${pom}" ] ; then
        read -r _ parent_artifact_id _ < <(parent_gav "${WS_DIR}/${pom}") || true
        if [ "${parent_artifact_id}" = "${artifact_id}" ] ; then
          set_parent_version "${WS_DIR}/${pom}" "${version}"
        fi
      fi
    done < <(git -C "${WS_DIR}" ls-files \
      'pom.xml' \
      'extensions/pom.xml' \
      'extensions/*/pom.xml')
  done

  # return the poms to be released
  echo "${poms}"
}

# arg1: version (optional)
# arg2: extension (optional)
update_version(){
  local extension extension_path version

  version=${1-${VERSION}}
  extension="${2-${EXTENSION_ID:-}}"
  extension_path="${WS_DIR}/extensions/${extension}"

  # Read extension group_id
  read -r extension_group_id _ < <(gav "${extension_path}/pom.xml")

  # update poms
  while read -r pom; do
    if [ -n "${pom}" ] ; then
      # Update project version
      set_project_version "${WS_DIR}/${pom}" "${version}"

      # Update the extension.version property
      set_property "${WS_DIR}/${pom}" "${extension//\//.}.extension.version" "${version}"

      # Update parent version
      read -r parent_group_id _ _ < <(parent_gav "${WS_DIR}/${pom}") || true
      if [[ "${parent_group_id}" == ${extension_group_id}* ]] ; then
        set_parent_version "${WS_DIR}/${pom}" "${version}"
      fi
    fi
  done < <(git -C "${WS_DIR}" ls-files \
    "extensions/${extension}/pom.xml" \
    "extensions/${extension}/*/pom.xml")
}

update_versions() {
  local extension selected
  IFS=',' read -r -a selected <<< "${EXTENSIONS}"
  for extension in "${selected[@]}"; do
    update_version "${VERSION}" "${extension}"
  done
}

create_tag() {
  local extension git_branch poms tag_name selected version extension_version release_id
  local branch_name release_name release_file expected_version

  # Select a release set or individual extension from the current branch.
  branch_name="$(git -C "${WS_DIR}" branch --show-current)"
  if [[ "${branch_name}" == sets/*/release-* ]] ; then
    release_name="${branch_name#sets/}"
    release_name="${release_name%/release-*}"
    if [[ ! "${release_name}" =~ ^[a-zA-Z0-9_-]+$ ]] ; then
      echo "ERROR: invalid release-set name ${release_name}" >&2
      exit 1
    fi
    release_file="${WS_DIR}/etc/releases/${release_name}.txt"
    EXTENSIONS=$(load_extension_set "${release_file}")
    release_id="sets/${release_name}"
    expected_version="${branch_name##*/release-}"
  else
    EXTENSIONS="$(resolve_extension)"
    release_id="${EXTENSIONS}"
  fi
  IFS=',' read -r -a selected <<< "${EXTENSIONS}"

  # Resolve a common release version from the selected POMs.
  for extension in "${selected[@]}"; do
    read -r _ _ extension_version < <(gav "${WS_DIR}/extensions/${extension}/pom.xml")
    extension_version=${extension_version%-SNAPSHOT}
    if [ -n "${version}" ] && [ "${version}" != "${extension_version}" ] ; then
      echo "ERROR: all selected extensions must share a release version (${extension}: ${extension_version}, expected ${version})" >&2
      exit 1
    fi
    version="${extension_version}"
  done
  # For release sets, require the version to match the input branch suffix.
  if [ -n "${expected_version}" ] && [ "${version}" != "${expected_version}" ] ; then
    echo "ERROR: release-set version ${version} does not match branch version ${expected_version}" >&2
    exit 1
  fi

  # Name the local working branch and release tag.
  git_branch="release/${release_id}/${version}"
  tag_name="${release_id}/${version}"
  git check-ref-format "refs/tags/${tag_name}"

  # Recreate the working branch without changing the input branch.
  git branch -D "${git_branch}" > /dev/null 2>&1 || true
  git checkout -b "${git_branch}"

  # Resolve shared parent versions once and collect POMs needing release.
  poms=$(update_parents)

  # Apply the release version to every selected extension.
  for extension in "${selected[@]}"; do
    update_version "${version}" "${extension}"
  done

  # Restrict the extension reactor to the release selection.
  set_modules "${WS_DIR}/extensions/pom.xml" "${EXTENSIONS}"

  # Git user info
  git config user.email || git config --global user.email "info@helidon.io"
  git config user.name || git config --global user.name "Helidon Robot"

  # Commit version changes
  git commit -a -m "Release ${release_id} ${version}"

  # Create and push a git tag
  git tag -f "${tag_name}"
  git push --force origin "refs/tags/${tag_name}:refs/tags/${tag_name}"

  # GitHub action outputs
  echo "version=${version}" >&6
  echo "tag=${tag_name}" >&6
  echo "extension=${selected[0]}" >&6
  echo "extensions=${EXTENSIONS}" >&6
  echo "artifact=${release_id//\//-}" >&6
  echo "poms=${poms}" >&6
}

# Invoke command
if [ "${COMMAND}" = update_version ] ; then
  update_versions
else
  ${COMMAND}
fi
