U=$1; end=$((SECONDS+400))
while [ $SECONDS -lt $end ]; do
  for r in iosctl/ready-*; do [ -e "$r" ] || continue; n=${r#iosctl/ready-}; [ -e iosctl/go-$n ] && continue
    xcrun simctl ui $U appearance light; sleep 1.5; xcrun simctl io $U screenshot ios/$n-light.png >/dev/null 2>&1
    xcrun simctl ui $U appearance dark; sleep 1.5; xcrun simctl io $U screenshot ios/$n-dark.png >/dev/null 2>&1
    xcrun simctl ui $U appearance light; touch iosctl/go-$n; echo shot $n; done
  [ -e iosctl/go-vault-name ] && break; sleep 0.5; done
