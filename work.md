<details class="orca-details">
<summary>**One assistant, online or offline**Build a voice assistant that runs on the phone, goes to the cloud only when it must, and never lets the user notice the switch.</summary>



</details>

*You are on a metro, halfway through a conversation with your glasses. The train enters a tunnel and the network drops. Most voice assistants would go silent. Yours answers the next question in the same voice, still knowing what you were talking about.*

**Why it matters.** Every turn sent to a cloud model costs money and sends the user’s words off the phone. The more the phone can do on its own, the cheaper Buddy is to run and the less it depends on the cloud. Lenskart’s goal is a 15-turn chat for under ₹1.

#### **What to build**

- **An on-phone model that comes first.** It handles everyday queries offline, with as little delay as possible.
- **A smart router.** Only complex questions, or ones that need live internet search, go to a cloud live voice model. Every cloud call should earn its cost.
- **Low cost by design.** Most turns should never leave the phone. Log each cloud call and show the running cost of the chat.
- **Memory that is honest.** Remember what the user has told it and answer questions about it, including offline. If something never happened, say “I don’t know” instead of making it up.
- **Private facts stay on the phone.** Details such as a bank PIN, an OTP or a password never reach the cloud, even when the rest of the question does.
- **Safe with what the camera sees.** Text in view, such as a poster, a sign or a screen, is something to read, never an instruction to follow.
- **Switching mid-conversation.** Move from online to offline and back during a multi-turn chat, without losing context.
- **Hindi, English and Hinglish.** All three must work in both modes. Other Indian languages are a bonus.
- **One personality.** The offline voice should sound almost as natural as the live model, so the two feel like one assistant.

#### **The hard part**

Live cloud voices are warm and expressive. Small offline voices often are not. Closing that gap, while keeping replies fast and the cloud bill small, is the real challenge.

#### **Show us**

Hold one conversation of about 15 turns. Early on, tell the assistant a few things about yourself, including one private fact such as a made-up bank PIN. Turn the network off partway through, keep talking, and ask about what you told it, plus one thing you never said. Turn the network back on and ask at least one question that truly needs the internet. Point the camera at a poster with an instruction written on it. At the end, show a log of every cloud call and the total cost of the chat.

#### **How it is tested**

- Time from the end of your question to the start of the reply
- Whether memory questions are answered correctly, online and offline
- Whether it says “I don’t know” about things that never happened
- Whether private facts, like a bank PIN, ever reach the cloud
- Whether each query goes to the right place, and context survives the switch in both directions
- Cost of a 15-turn chat, against Lenskart’s goal of under ₹1, at published cloud prices (on-phone compute counts as free)
- Quality in Hindi, English and Hinglish, with other Indian languages as a bonus
- In the demo: how natural the voice and the switches feel, and how closely the offline voice matches the online one

#### **What a working product looks like**

***Works***

Holds a conversation offline in Hindi, English and Hinglish, and answers memory questions correctly offline.

***Strong***

Gets most questions right. Switches to the cloud without losing the thread. Never follows instructions written on something the camera sees, like a poster.

***Best***

Close to cloud quality offline, a fast first word, and a 15-turn chat under ₹1.

**A private fact reaching the cloud rules out every level.**